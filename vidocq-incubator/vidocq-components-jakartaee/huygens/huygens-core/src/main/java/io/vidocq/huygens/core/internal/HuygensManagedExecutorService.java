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
package io.vidocq.huygens.core.internal;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * H1+H2 (PLAN.md): a {@link ManagedExecutorService} whose tasks run on virtual threads
 * (decision D4: {@link Executors#newVirtualThreadPerTaskExecutor()}, no platform-thread
 * pool) and under the thread context captured from the submitting thread (decision D3:
 * the spec's own SPI, {@code jakarta.enterprise.concurrent.spi}, discovered through
 * {@link java.util.ServiceLoader}).
 *
 * <p>The {@link ExecutorService} contract is delegated to the JDK executor, which keeps
 * the lifecycle semantics (shutdown, awaitTermination, invokeAll/invokeAny timeouts,
 * rejection after shutdown) exactly those of the JDK. Every submitted task is wrapped:
 * the context is captured on the submitting thread, applied on the execution thread and
 * restored afterwards. Pre-contextualized actions (created by {@link ContextService})
 * are not wrapped again — they keep their own captured context.
 *
 * <p>A submitted {@link jakarta.enterprise.concurrent.ManagedTask} carries its execution
 * properties into the capture and its {@link jakarta.enterprise.concurrent.ManagedTaskListener}
 * is notified per the spec javadoc — submitted before the task can start, starting before
 * the run, done with the failure or after aborted on a cancellation — through the
 * {@link ManagedFutureTask} the executor hands to its delegate. {@code execute} carries no
 * {@link Future}, so it notifies no listener; {@code invokeAll}/{@code invokeAny} delegate
 * to the JDK executor and do not notify listeners yet (follow-up).
 *
 * <p>The completion-stage factory methods return futures whose default asynchronous
 * execution facility captures the context of the code that creates each dependent
 * stage, as the spec javadoc requires.
 */
public final class HuygensManagedExecutorService implements ManagedExecutorService {

    private final ExecutorService delegate;
    private final ContextCapture contextCapture;
    private final Map<String, ContextTreatment> treatments;
    private final ExecutorTuning tuning;

    public HuygensManagedExecutorService() {
        this(Executors.newVirtualThreadPerTaskExecutor(), ContextCapture.discover());
    }

    /**
     * An executor with an explicit provider list, for containers that assemble their own
     * providers instead of relying on {@link java.util.ServiceLoader} discovery.
     */
    public HuygensManagedExecutorService(ContextCapture contextCapture) {
        this(contextCapture, Map.of());
    }

    /**
     * An executor whose captures honor per-type treatments (PLAN.md point 2): the
     * {@code context} attribute of a definition names the {@code ContextService} whose
     * propagated/cleared/unchanged lists apply to the tasks of this executor.
     */
    public HuygensManagedExecutorService(ContextCapture contextCapture, Map<String, ContextTreatment> treatments) {
        this(contextCapture, treatments, io.vidocq.huygens.core.Huygens.Tuning.NONE);
    }

    /**
     * An executor with the tuning attributes of a definition ({@code maxAsync} bounding
     * the concurrently running tasks, {@code hungTaskThresholdMillis} reporting hung tasks).
     */
    public HuygensManagedExecutorService(ContextCapture contextCapture, Map<String, ContextTreatment> treatments,
            io.vidocq.huygens.core.Huygens.Tuning tuning) {
        this(Executors.newVirtualThreadPerTaskExecutor(), contextCapture, treatments, tuning);
    }

    private HuygensManagedExecutorService(ExecutorService delegate, ContextCapture contextCapture) {
        this(delegate, contextCapture, Map.of());
    }

    private HuygensManagedExecutorService(ExecutorService delegate, ContextCapture contextCapture,
            Map<String, ContextTreatment> treatments) {
        this(delegate, contextCapture, treatments, io.vidocq.huygens.core.Huygens.Tuning.NONE);
    }

    private HuygensManagedExecutorService(ExecutorService delegate, ContextCapture contextCapture,
            Map<String, ContextTreatment> treatments, io.vidocq.huygens.core.Huygens.Tuning tuning) {
        this.delegate = delegate;
        this.contextCapture = contextCapture;
        this.treatments = Map.copyOf(treatments);
        this.tuning = new ExecutorTuning(tuning);
    }

    // --- context capture -----------------------------------------------------------

    ContextCapture.CapturedContext captureContext() {
        return contextCapture.capture(Map.of(), treatments);
    }

    /**
     * An executor that captures the context of the thread calling this method and
     * applies it around each submitted task. Used as the default asynchronous execution
     * facility of the futures this executor creates, so that each dependent stage runs
     * under the context of the code that creates it.
     */
    Executor capturingExecutor() {
        ContextCapture.CapturedContext captured = captureContext();
        return command -> executeWithCaptured(captured, command);
    }

    void executeWithCaptured(ContextCapture.CapturedContext captured, Runnable command) {
        delegate.execute(tuning.tuned(() -> {
            ContextCapture.Restorer restorer = captured.begin();
            try {
                command.run();
            } finally {
                restorer.endContext();
            }
        }, identity(command, Map.of())));
    }

    private Runnable wrap(Runnable command) {
        if (command instanceof ContextualTask) {
            return command; // pre-contextualized: run as-is, keep its own context, capture nothing
        }
        return contextual(command, captureContext());
    }

    private Runnable contextual(Runnable command, ContextCapture.CapturedContext captured) {
        return () -> {
            ContextCapture.Restorer restorer = captured.begin();
            try {
                command.run();
            } finally {
                restorer.endContext();
            }
        };
    }

    private <T> Callable<T> wrap(Callable<T> task) {
        if (task instanceof ContextualTask) {
            return task;
        }
        return contextual(task, captureContext());
    }

    private <T> Callable<T> contextual(Callable<T> task, ContextCapture.CapturedContext captured) {
        return () -> {
            ContextCapture.Restorer restorer = captured.begin();
            try {
                return task.call();
            } finally {
                restorer.endContext();
            }
        };
    }

    private <T> List<Callable<T>> wrapAll(Collection<? extends Callable<T>> tasks) {
        List<Callable<T>> wrapped = new ArrayList<>(tasks.size());
        for (Callable<T> task : tasks) {
            wrapped.add(wrap(task));
        }
        return wrapped;
    }

    // --- ExecutorService contract, delegated to the JDK executor -------------------

    @Override
    public void execute(Runnable command) {
        delegate.execute(tuning.tuned(wrap(command), identity(command, Map.of())));
    }

    @Override
    public void shutdown() {
        delegate.shutdown();
    }

    @Override
    public List<Runnable> shutdownNow() {
        return delegate.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
        return delegate.isShutdown();
    }

    @Override
    public boolean isTerminated() {
        return delegate.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.awaitTermination(timeout, unit);
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
        return submitTask(task, null, null);
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
        return submitTask(null, task, result);
    }

    @Override
    public Future<?> submit(Runnable task) {
        return submitTask(null, task, null);
    }

    /**
     * Submits a task with its {@link ManagedTaskListener} callbacks (spec javadoc): the
     * execution properties reach the context capture, {@code taskSubmitted} fires before
     * the task can enter the starting state, and the future notifies
     * {@code taskStarting}, then {@code taskDone} — with the task's failure, or after
     * {@code taskAborted} on a cancellation. A rejected task still gets {@code taskDone}
     * with the rejection. {@link #execute(Runnable)} carries no {@link Future}, so it
     * notifies no listener.
     */
    private <T> Future<T> submitTask(Callable<T> callable, Runnable runnable, T result) {
        Object task = callable != null ? callable : runnable;
        Objects.requireNonNull(task, "task");
        ManagedTaskListener listener = null;
        Map<String, String> props = Map.of();
        if (task instanceof ManagedTask managedTask) {
            listener = managedTask.getManagedTaskListener();
            Map<String, String> executionProperties = managedTask.getExecutionProperties();
            if (executionProperties != null) {
                props = executionProperties;
            }
        }
        ManagedFutureTask<T> future;
        String identity = identity(task, props);
        if (task instanceof ContextualTask) {
            // pre-contextualized: run as-is, keep its own context, capture nothing
            future = callable != null
                    ? new ManagedFutureTask<>(tuning.tuned(callable, identity), this, task, listener)
                    : new ManagedFutureTask<>(tuning.tuned(runnable, identity), result, this, task, listener);
        } else {
            ContextCapture.CapturedContext captured = contextCapture.capture(props, treatments);
            future = callable != null
                    ? new ManagedFutureTask<>(tuning.tuned(contextual(callable, captured), identity), this, task, listener)
                    : new ManagedFutureTask<>(tuning.tuned(contextual(runnable, captured), identity), result, this, task, listener);
        }
        if (listener != null) {
            listener.taskSubmitted(future, this, task);
        }
        try {
            delegate.execute(future);
        } catch (RuntimeException rejected) {
            if (listener != null) {
                listener.taskDone(future, this, task, rejected);
            }
            throw rejected;
        }
        return future;
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) throws InterruptedException {
        return delegate.invokeAll(wrapAll(tasks));
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException {
        return delegate.invokeAll(wrapAll(tasks), timeout, unit);
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks) throws InterruptedException,
            ExecutionException {
        return delegate.invokeAny(wrapAll(tasks));
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return delegate.invokeAny(wrapAll(tasks), timeout, unit);
    }

    @Override
    public void close() {
        delegate.close();
        tuning.close();
    }

    /** The name a hung-task report names: the IDENTITY_NAME property, else the task class. */
    private static String identity(Object task, Map<String, String> props) {
        if (task instanceof HuygensScheduledFuture<?> scheduled) {
            return scheduled.identity();
        }
        return props.getOrDefault(jakarta.enterprise.concurrent.ManagedTask.IDENTITY_NAME, task.getClass().getName());
    }

    // --- ManagedExecutorService: completion-stage factory methods -------------------

    @Override
    public <U> CompletableFuture<U> completedFuture(U value) {
        ManagedCompletableFuture<U> future = new ManagedCompletableFuture<>(this);
        future.complete(value);
        return future;
    }

    @Override
    public <U> CompletionStage<U> completedStage(U value) {
        return completedFuture(value);
    }

    @Override
    public <U> CompletableFuture<U> failedFuture(Throwable ex) {
        ManagedCompletableFuture<U> future = new ManagedCompletableFuture<>(this);
        future.completeExceptionally(ex);
        return future;
    }

    @Override
    public <U> CompletionStage<U> failedStage(Throwable ex) {
        return failedFuture(ex);
    }

    @Override
    public <T> CompletableFuture<T> copy(CompletableFuture<T> stage) {
        ManagedCompletableFuture<T> copy = new ManagedCompletableFuture<>(this);
        stage.whenComplete((value, error) -> {
            if (error == null) {
                copy.complete(value);
            } else {
                copy.completeExceptionally(error);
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
        return new ManagedCompletableFuture<>(this);
    }

    /** Package-private factory for {@link HuygensContextService#withContextCapture}. */
    <T> CompletableFuture<T> newManagedFuture() {
        return new ManagedCompletableFuture<>(this);
    }

    @Override
    public CompletableFuture<Void> runAsync(Runnable runnable) {
        ManagedCompletableFuture<Void> future = new ManagedCompletableFuture<>(this);
        future.completeAsync(() -> {
            runnable.run();
            return null;
        }, capturingExecutor());
        return future;
    }

    @Override
    public <U> CompletableFuture<U> supplyAsync(Supplier<U> supplier) {
        ManagedCompletableFuture<U> future = new ManagedCompletableFuture<>(this);
        future.completeAsync(supplier, capturingExecutor());
        return future;
    }

    @Override
    public ContextService getContextService() {
        return new HuygensContextService(this, contextCapture, treatments);
    }

    /**
     * A {@link CompletableFuture} whose default asynchronous execution facility is an
     * executor that captures the context of the code creating each dependent stage and
     * runs it on this managed executor (spec javadoc of
     * {@link ManagedExecutorService#completedFuture(Object)}).
     */
    private static final class ManagedCompletableFuture<T> extends CompletableFuture<T> {

        private final HuygensManagedExecutorService executor;

        private ManagedCompletableFuture(HuygensManagedExecutorService executor) {
            this.executor = executor;
        }

        @Override
        public Executor defaultExecutor() {
            return executor.capturingExecutor();
        }

        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() {
            return new ManagedCompletableFuture<>(executor);
        }
    }
}
