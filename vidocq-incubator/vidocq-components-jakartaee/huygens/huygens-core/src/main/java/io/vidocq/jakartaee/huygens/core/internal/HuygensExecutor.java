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
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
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
 */
public final class HuygensExecutor extends AbstractExecutorService implements ManagedExecutorService {

    private final String name;
    private final ContextService context;
    private final ExecutorService delegate;
    private final Semaphore bound;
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
        if (shutdown) {
            throw new RejectedExecutionException("Executor '" + name + "' is shut down");
        }
        if (command instanceof HuygensFutureTask<?> huygensTask) {
            huygensTask.taskSubmitted(this);
        }
        // The context of the submitting thread is captured here, and applied when the
        // task runs on one of the executor's threads.
        Runnable contextual = context instanceof HuygensContextService huygens
                ? huygens.propagate(command)
                : command;
        boolean tracked = command instanceof Future<?>;
        if (tracked) {
            tasks.add((Future<?>) command);
        }
        try {
            delegate.execute(() -> {
                try {
                    runBounded(contextual);
                } finally {
                    if (tracked) {
                        tasks.remove(command);
                    }
                }
            });
        } catch (RuntimeException | Error e) {
            if (tracked) {
                tasks.remove(command);
            }
            throw e;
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

    /** The Huygens context service of this executor, or null if there is none. */
    private HuygensContextService huygensContext() {
        return context instanceof HuygensContextService huygens ? huygens : null;
    }

    /** Runs the task, holding a permit of the bound while it runs. */
    private void runBounded(Runnable task) {
        if (bound == null) {
            task.run();
            return;
        }
        boolean acquired = false;
        try {
            bound.acquire();
            acquired = true;
            task.run();
        } catch (InterruptedException e) {
            // Shut down while queued: the task never runs. A submission racing the shutdown may
            // have missed the cancellation there, and its get() must not hang.
            if (task instanceof Future<?> future) {
                future.cancel(false);
            }
            Thread.currentThread().interrupt();
        } finally {
            if (acquired) {
                bound.release();
            }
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
        public void run() {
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
