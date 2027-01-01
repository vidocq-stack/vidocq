/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.jakartaee.huygens.core.internal;

import io.vidocq.jakartaee.huygens.core.ExecutorSettings;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The {@link ManagedExecutorService} of Huygens: one thread per task
 * ({@link Executors#newThreadPerTaskExecutor}), virtual or platform depending on
 * the {@link ExecutorSettings}, and at most {@code maxAsync} tasks running at
 * once when the bound is positive (a {@link Semaphore} acquired by each task
 * before it runs). The lifecycle methods of the
 * {@link java.util.concurrent.ExecutorService} interface throw
 * {@link IllegalStateException}: only
 * {@code Huygens.shutdown(ManagedExecutorService)} stops the executor, by
 * rejecting new tasks, cancelling the tasks not complete yet and interrupting
 * the threads.
 * <p>
 * Sealed: the managed scheduled executor service of Huygens extends it
 * ({@link HuygensScheduledExecutor}).
 */
public sealed class HuygensExecutor extends AbstractExecutorService implements ManagedExecutorService
        permits HuygensScheduledExecutor {

    private final String name;
    private final ContextService context;
    private final ExecutorService delegate;
    private final Semaphore bound;
    // Set while the current thread holds a permit of the bound: a task that
    // blocks on the result of its own executor gives the permit back while it
    // waits (see awaiting), so the bound never deadlocks.
    private final ThreadLocal<Boolean> holdingPermit = new ThreadLocal<>();
    // The futures handed to the applications, removed when they complete.
    private final Set<Future<?>> tasks = ConcurrentHashMap.newKeySet();
    private volatile boolean shutdown;

    public HuygensExecutor(String name, ExecutorSettings settings, ContextService context) {
        this.name = Objects.requireNonNull(name);
        // A Huygens context service gets this executor as its default executor,
        // so that withContextCapture produces futures whose *Async methods use it.
        this.context = context instanceof HuygensContextService huygens ? huygens.withExecutor(this) : context;
        ThreadFactory factory = settings.virtual()
                ? Thread.ofVirtual().name(name + "-", 0).factory()
                : Thread.ofPlatform().daemon(true).name(name + "-", 0).factory();
        this.delegate = Executors.newThreadPerTaskExecutor(factory);
        this.bound = settings.maxAsync() > 0 ? new Semaphore(settings.maxAsync()) : null;
    }

    @Override
    public void execute(Runnable command) {
        checkRunning();
        if (command instanceof HuygensFutureTask<?> huygensTask) {
            huygensTask.taskSubmitted(this);
        }
        // The context of the submitting thread is captured here, and applied when the
        // task runs on one of the executor's threads.
        Runnable contextual = context instanceof HuygensContextService huygens
                ? huygens.propagate(command)
                : command;
        Future<?> future = command instanceof Future<?> f ? f : null;
        boolean tracked = future != null;
        if (tracked) {
            tasks.add(future);
        }
        boolean submitted = false;
        try {
            delegate.execute(() -> {
                try {
                    runBounded(contextual, command);
                } finally {
                    if (tracked) {
                        tasks.remove(future);
                    }
                }
            });
            submitted = true;
        } finally {
            // Also when an Error stops the submission: the future must not stay tracked.
            if (!submitted && tracked) {
                tasks.remove(future);
            }
        }
    }

    @Override
    protected <T> RunnableFuture<T> newTaskFor(Runnable runnable, T value) {
        return new HuygensFutureTask<>(runnable, value,
                context instanceof HuygensContextService huygens ? huygens : null);
    }

    @Override
    protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
        return new HuygensFutureTask<>(callable,
                context instanceof HuygensContextService huygens ? huygens : null);
    }

    /**
     * Submits each task directly through {@link #execute(Runnable)} with the
     * {@link HuygensFutureTask} created by {@link #newTaskFor(Callable)}, so the
     * {@link jakarta.enterprise.concurrent.ManagedTaskListener} is notified of
     * {@code taskSubmitted} with this executor. The default
     * {@link AbstractExecutorService#invokeAny} would go through an
     * {@link java.util.concurrent.ExecutorCompletionService}, which wraps the task
     * in a {@code QueueingFuture} that hides the {@link HuygensFutureTask} from
     * {@code execute()}.
     */
    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks)
            throws InterruptedException, ExecutionException {
        try {
            return invokeFirst(tasks, false, 0);
        } catch (TimeoutException cannotHappen) {
            throw new AssertionError(cannotHappen);
        }
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return invokeFirst(tasks, true, unit.toNanos(timeout));
    }

    // awaiting is generic over one exception type, so the three are inferred as Exception and rethrown by the catch.
    @SuppressWarnings("java:S1130")
    private <T> T invokeFirst(Collection<? extends Callable<T>> tasks, boolean timed, long timeoutNanos)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (tasks.isEmpty()) {
            throw new IllegalArgumentException("tasks is empty");
        }
        List<RunnableFuture<T>> futures = new ArrayList<>(tasks.size());
        for (Callable<T> task : tasks) {
            RunnableFuture<T> future = newTaskFor(task);
            futures.add(future);
            execute(future);
        }
        long deadline = timed ? System.nanoTime() + timeoutNanos : 0;
        try {
            // The waiting loop runs without the permit: a task that invokes any of
            // its own executor must not hold the bound while it waits for the tasks.
            return awaiting(() -> awaitAny(futures, timed, deadline));
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** The waiting loop of {@link #invokeFirst}, run inside {@link #awaiting(Blocking)}. */
    private <T> T awaitAny(List<RunnableFuture<T>> futures, boolean timed, long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        Set<RunnableFuture<T>> pending = new HashSet<>(futures);
        ExecutionException lastException = null;
        while (!pending.isEmpty()) {
            PollResult<T> poll = pollDone(pending);
            if (poll.completed() != null) {
                // The first successful task wins: cancel the others.
                cancelAll(pending);
                return poll.completed();
            }
            if (poll.failure() != null) {
                lastException = poll.failure();
            }
            if (pending.isEmpty()) {
                break;
            }
            if (timed && System.nanoTime() >= deadline) {
                cancelAll(pending);
                throw new TimeoutException();
            }
            Thread.sleep(10);
        }
        if (lastException != null) {
            throw lastException;
        }
        throw new ExecutionException(new CancellationException("All tasks were cancelled"));
    }

    /** The outcome of one pass over the done futures: a result, a failure, or nothing. */
    private record PollResult<T>(T completed, ExecutionException failure) {
    }

    /** Removes and inspects the done futures of {@code pending}, in iteration order. */
    private <T> PollResult<T> pollDone(Set<RunnableFuture<T>> pending) throws InterruptedException {
        ExecutionException failure = null;
        Iterator<RunnableFuture<T>> it = pending.iterator();
        while (it.hasNext()) {
            RunnableFuture<T> future = it.next();
            if (future.isDone()) {
                it.remove();
                try {
                    return new PollResult<>(future.get(), null);
                } catch (ExecutionException e) {
                    failure = e;
                } catch (CancellationException _) {
                    // Cancelled: just remove it from the pending set.
                }
            }
        }
        return new PollResult<>(null, failure);
    }

    private static void cancelAll(Set<? extends Future<?>> pending) {
        for (Future<?> f : pending) {
            f.cancel(true);
        }
    }

    /** The Huygens context service of this executor, or null if there is none. */
    final HuygensContextService huygensContext() {
        return context instanceof HuygensContextService huygens ? huygens : null;
    }

    /** Rejects a new task when the executor is shut down by {@link #shutdownByHuygens()}. */
    final void checkRunning() {
        if (shutdown) {
            throw new RejectedExecutionException("Executor '" + name + "' is shut down");
        }
    }

    /**
     * Submits a task directly on the executor's threads, without taking a permit of
     * the bound and without the tracking of {@link #execute(Runnable)}: the tasks
     * scheduled with schedule* do not count towards maxAsync.
     */
    final void executeUnbounded(Runnable task) {
        delegate.execute(task);
    }

    /** Tracks a future until it completes, so the shutdown cancels it. */
    final void trackTask(Future<?> future) {
        tasks.add(future);
    }

    /** Stops tracking a future, after it completed. */
    final void untrackTask(Future<?> future) {
        tasks.remove(future);
    }

    /**
     * Runs the task, holding a permit of the bound while it runs. The {@code original}
     * command is the one passed to {@link #execute(Runnable)}, before the context
     * service wrapped it: when the thread is interrupted while queued, the original
     * command is cancelled if it is a {@link Future}, so a submission racing the
     * shutdown does not leave its {@code get()} hanging.
     */
    private void runBounded(Runnable task, Runnable original) {
        if (bound == null) {
            task.run();
            return;
        }
        boolean acquired = false;
        try {
            bound.acquire();
            acquired = true;
            if (shutdown) {
                // The permit was freed by a task the shutdown interrupted, before this one was cancelled.
                cancelQueued(original);
                return;
            }
            holdingPermit.set(Boolean.TRUE);
            task.run();
        } catch (InterruptedException _) {
            // Shut down while queued: the task never runs. A submission racing the shutdown may
            // have missed the cancellation there, and its get() must not hang.
            cancelQueued(original);
            Thread.currentThread().interrupt();
        } finally {
            if (acquired) {
                holdingPermit.remove();
                bound.release();
            }
        }
    }

    private static void cancelQueued(Runnable original) {
        if (original instanceof Future<?> future) {
            future.cancel(false);
        }
    }

    /**
     * A blocking wait, run without holding a permit of the bound when the current
     * thread holds one. A task of a bounded executor that blocks on the result of
     * its own executor would deadlock otherwise: with {@code maxAsync} tasks all
     * waiting on each other, no task can ever run. The permit is given back while
     * {@code wait} blocks and taken again before this method returns, so the bound
     * still holds for the tasks that actually run.
     */
    <V, X extends Exception> V awaiting(Blocking<V, X> wait) throws X {
        if (bound == null || !Boolean.TRUE.equals(holdingPermit.get())) {
            return wait.await();
        }
        holdingPermit.remove();
        bound.release();
        try {
            return wait.await();
        } finally {
            bound.acquireUninterruptibly();
            holdingPermit.set(Boolean.TRUE);
        }
    }

    /** A blocking wait that throws its own exception: the argument of {@link #awaiting(Blocking)}. */
    @FunctionalInterface
    interface Blocking<V, X extends Exception> {
        V await() throws X;
    }

    /**
     * Refuses an action that implements {@link ManagedTask}: the lifecycle of a
     * managed task belongs to the container, so a completion stage backed by this
     * executor must not be supplied with one. Submitted tasks ({@code submit},
     * {@code execute}, {@code invokeAll}) are not concerned.
     */
    private static void refuseManagedTask(Object action) {
        if (action instanceof ManagedTask) {
            throw new IllegalArgumentException(
                    "A completion stage backed by a ManagedExecutorService must not be supplied with a ManagedTask action");
        }
    }

    /**
     * Stops the executor: new tasks are rejected, the tasks not complete yet are
     * cancelled and the threads are interrupted, so a task queued on the bound
     * never runs.
     */
    public void shutdownByHuygens() {
        shutdown = true;
        for (Future<?> task : tasks) {
            task.cancel(true);
        }
        delegate.shutdownNow();
    }

    @Override
    public void shutdown() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public List<Runnable> shutdownNow() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public boolean isShutdown() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public boolean isTerminated() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public void close() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public ContextService getContextService() {
        return context;
    }

    @Override
    public CompletableFuture<Void> runAsync(Runnable runnable) {
        refuseManagedTask(runnable);
        HuygensContextService huygens = huygensContext();
        ContextCapture capture = huygens != null ? huygens.captureContext() : null;
        HuygensCompletableFuture<Void> future = new HuygensCompletableFuture<>(this, huygens);
        track(future);
        try {
            execute(new AsyncTask<>(future, () -> {
                runnable.run();
                return null;
            }, capture));
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
            throw e;
        }
        return future;
    }

    @Override
    public <U> CompletableFuture<U> supplyAsync(Supplier<U> supplier) {
        refuseManagedTask(supplier);
        HuygensContextService huygens = huygensContext();
        ContextCapture capture = huygens != null ? huygens.captureContext() : null;
        HuygensCompletableFuture<U> future = new HuygensCompletableFuture<>(this, huygens);
        track(future);
        try {
            execute(new AsyncTask<>(future, supplier, capture));
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
            throw e;
        }
        return future;
    }

    /**
     * A task submitted by {@link #runAsync(Runnable)} or {@link #supplyAsync(Supplier)}:
     * it applies its own {@link ContextCapture} around the supplier, so a snapshot
     * {@code begin()} that throws completes the future exceptionally instead of
     * leaving it hanging. It implements {@link HuygensContextService.Contextual} so
     * the executor does not wrap it a second time.
     */
    private static final class AsyncTask<U> implements Runnable, HuygensContextService.Contextual {

        private final HuygensCompletableFuture<U> future;
        private final Supplier<U> supplier;
        private final ContextCapture capture;

        AsyncTask(HuygensCompletableFuture<U> future, Supplier<U> supplier, ContextCapture capture) {
            this.future = future;
            this.supplier = supplier;
            this.capture = capture;
        }

        @Override
        @SuppressWarnings("java:S1181") // The future must complete exceptionally even when the task throws an Error.
        public void run() {
            if (future.isDone()) {
                // Cancelled while queued: the supplier must not run.
                return;
            }
            try {
                U value = capture != null ? capture.get(supplier) : supplier.get();
                future.complete(value);
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        }
    }

    private void track(CompletableFuture<?> future) {
        tasks.add(future);
        future.whenComplete((value, error) -> tasks.remove(future));
    }

    @Override
    public <U> CompletableFuture<U> completedFuture(U value) {
        HuygensCompletableFuture<U> future = new HuygensCompletableFuture<>(this, huygensContext());
        future.complete(value);
        return future;
    }

    @Override
    public <U> CompletionStage<U> completedStage(U value) {
        return completedFuture(value);
    }

    @Override
    public <U> CompletableFuture<U> failedFuture(Throwable ex) {
        HuygensCompletableFuture<U> future = new HuygensCompletableFuture<>(this, huygensContext());
        future.completeExceptionally(ex);
        return future;
    }

    @Override
    public <U> CompletionStage<U> failedStage(Throwable ex) {
        return failedFuture(ex);
    }

    @Override
    public <T> CompletableFuture<T> copy(CompletableFuture<T> stage) {
        HuygensCompletableFuture<T> copy = new HuygensCompletableFuture<>(this, huygensContext());
        stage.whenComplete((value, error) -> {
            if (error != null) {
                copy.completeExceptionally(error);
            } else {
                copy.complete(value);
            }
        });
        return copy;
    }

    @Override
    public <T> CompletionStage<T> copy(CompletionStage<T> stage) {
        return copy(stage.toCompletableFuture());
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
        return new HuygensCompletableFuture<>(this, huygensContext());
    }
}
