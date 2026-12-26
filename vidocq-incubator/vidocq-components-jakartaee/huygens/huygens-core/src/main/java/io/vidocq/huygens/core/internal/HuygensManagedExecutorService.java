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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * H1+H2 (PLAN.md): a {@link ManagedExecutorService} whose tasks run on virtual threads
 * (decision D4: {@link Executors#newVirtualThreadPerTaskExecutor()}, no platform-thread
 * pool) and under the thread context captured from the submitting thread (decision D3:
 * the spec's own SPI, {@code jakarta.enterprise.concurrent.spi}, discovered through
 * {@link java.util.ServiceLoader}).
 *
 * <p>The {@link ExecutorService} contract is delegated to the JDK executor, except the
 * lifecycle methods: the application server manages the lifecycle, so {@code shutdown},
 * {@code shutdownNow}, {@code isShutdown}, {@code isTerminated} and {@code awaitTermination}
 * throw {@link IllegalStateException} (Jakarta Concurrency 3.1, provider requirements);
 * the container-internal path is the {@code *Container} methods, reached by the CDI
 * disposer. Every submitted task is wrapped:
 * the context is captured on the submitting thread, applied on the execution thread and
 * restored afterwards. Pre-contextualized actions (created by {@link ContextService})
 * are not wrapped again — they keep their own captured context.
 *
 * <p>A submitted {@link jakarta.enterprise.concurrent.ManagedTask} carries its execution
 * properties into the capture and its {@link jakarta.enterprise.concurrent.ManagedTaskListener}
 * is notified per the spec javadoc — submitted before the task can start, starting before
 * the run, done with the failure or after aborted on a cancellation — through the
 * {@link ManagedFutureTask} the executor hands to its delegate. {@code execute} carries no
 * {@link Future}, so it notifies no listener; {@code invokeAny} submits through the same
 * managed path (listeners included); {@code invokeAll} still delegates to the JDK executor
 * and does not notify listeners (follow-up — same spec sentence as invokeAny).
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
    /**
     * The executor instance the {@link ManagedTaskListener} callbacks name — the one the task
     * was submitted to (spec javadoc of ManagedTaskListener: "@param executor the executor used
     * to run the associated Future"). A scheduled executor delegates its submissions to an
     * internal core executor and names itself here, so the listener sees the facade the
     * application called, not the internal delegate. Set once, before any submission.
     */
    private final AtomicReference<ManagedExecutorService> listenerExecutor = new AtomicReference<>(this);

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

    /**
     * Names the executor the listener callbacks must see — called by the scheduled executor
     * that delegates its submissions to this core, before any task is submitted.
     */
    void listenerExecutor(ManagedExecutorService listenerExecutor) {
        this.listenerExecutor.set(listenerExecutor);
    }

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
        // JDK 25 ExecutorService.invokeAll/invokeAny: "NullPointerException - if tasks or any of
        // its elements are null" — checked eagerly, before any task is submitted.
        Objects.requireNonNull(tasks, "tasks");
        List<Callable<T>> wrapped = new ArrayList<>(tasks.size());
        for (Callable<T> task : tasks) {
            wrapped.add(wrap(Objects.requireNonNull(task, "task element")));
        }
        return wrapped;
    }

    // --- ExecutorService contract, delegated to the JDK executor -------------------

    @Override
    public void execute(Runnable command) {
        delegate.execute(tuning.tuned(wrap(command), identity(command, Map.of())));
    }

    // --- ExecutorService lifecycle: forbidden to applications -------------------------
    //
    // Jakarta Concurrency 3.1, "Jakarta EE Product Provider Requirements" for
    // ManagedExecutorService: the lifecycle is managed by the application server, so
    // every lifecycle operation throws IllegalStateException. The container-internal
    // shutdown path is exposed as the *Container methods below, reached by the CDI
    // disposer through Huygens.shutdownManagedExecutorService.

    private static final String LIFECYCLE_MANAGED =
            "the lifecycle of a ManagedExecutorService is managed by the application server"
                    + " (Jakarta Concurrency 3.1)";

    @Override
    public void shutdown() {
        throw new IllegalStateException(LIFECYCLE_MANAGED);
    }

    @Override
    public List<Runnable> shutdownNow() {
        throw new IllegalStateException(LIFECYCLE_MANAGED);
    }

    @Override
    public boolean isShutdown() {
        throw new IllegalStateException(LIFECYCLE_MANAGED);
    }

    @Override
    public boolean isTerminated() {
        throw new IllegalStateException(LIFECYCLE_MANAGED);
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        throw new IllegalStateException(LIFECYCLE_MANAGED);
    }

    /** Container-internal shutdown — the CDI disposer path; applications get {@link IllegalStateException}. */
    public void shutdownContainer() {
        delegate.shutdown();
    }

    /** Container-internal immediate shutdown — the CDI disposer path. */
    public List<Runnable> shutdownNowContainer() {
        return delegate.shutdownNow();
    }

    /** Container-internal state probe — the CDI disposer path. */
    public boolean isShutdownContainer() {
        return delegate.isShutdown();
    }

    /** Container-internal state probe — the CDI disposer path. */
    public boolean isTerminatedContainer() {
        return delegate.isTerminated();
    }

    /** Container-internal termination wait — the CDI disposer path. */
    public boolean awaitTerminationContainer(long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.awaitTermination(timeout, unit);
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
        return submitTask(task, null, null, null);
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
        return submitTask(null, task, result, null);
    }

    @Override
    public Future<?> submit(Runnable task) {
        return submitTask(null, task, null, null);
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
    private <T> ManagedFutureTask<T> submitTask(Callable<T> callable, Runnable runnable, T result,
            BlockingQueue<ManagedFutureTask<T>> completionQueue) {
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
        ManagedExecutorService listenerFacade = listenerExecutor.get();
        if (task instanceof ContextualTask) {
            // pre-contextualized: run as-is, keep its own context, capture nothing
            future = callable != null
                    ? new ManagedFutureTask<>(tuning.tuned(callable, identity), listenerFacade, task, listener, completionQueue)
                    : new ManagedFutureTask<>(tuning.tuned(runnable, identity), result, listenerFacade, task, listener, completionQueue);
        } else {
            ContextCapture.CapturedContext captured = contextCapture.capture(props, treatments);
            future = callable != null
                    ? new ManagedFutureTask<>(tuning.tuned(contextual(callable, captured), identity), listenerFacade, task, listener, completionQueue)
                    : new ManagedFutureTask<>(tuning.tuned(contextual(runnable, captured), identity), result, listenerFacade, task, listener, completionQueue);
        }
        if (listener != null) {
            listener.taskSubmitted(future, listenerFacade, task);
        }
        try {
            delegate.execute(future);
        } catch (RuntimeException rejected) {
            if (listener != null) {
                listener.taskDone(future, listenerFacade, task, rejected);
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
        try {
            return doInvokeAny(tasks, 0, false);
        } catch (TimeoutException e) {
            // unreachable: the untimed variant waits on take(), never on a deadline
            throw new IllegalStateException("the untimed invokeAny cannot time out", e);
        }
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        Objects.requireNonNull(unit, "unit");
        return doInvokeAny(tasks, unit.toNanos(timeout), true);
    }

    /**
     * The managed {@code invokeAny} (audit violation G, rows D8, G1, G4): every task is
     * submitted through the managed path — context capture, tuning and the
     * {@link ManagedTaskListener} callbacks — because spec 3.1 section 3.2 lists
     * {@code invokeAny} among the submission methods that register a listener "to receive
     * lifecycle events notifications". The first successful result is returned; on any
     * return, normal or exceptional, the tasks that have not completed are cancelled (JDK 25
     * {@code ExecutorService.invokeAny}), which notifies their listeners
     * ({@code taskAborted} with a {@link CancellationException}, then {@code taskDone}).
     */
    private <T> T doInvokeAny(Collection<? extends Callable<T>> tasks, long timeoutNanos, boolean timed)
            throws InterruptedException, ExecutionException, TimeoutException {
        Objects.requireNonNull(tasks, "tasks");
        if (tasks.isEmpty()) {
            throw new IllegalArgumentException("invokeAny: tasks is empty");
        }
        for (Callable<T> task : tasks) {
            Objects.requireNonNull(task, "task element");
        }
        BlockingQueue<ManagedFutureTask<T>> completed = new LinkedBlockingQueue<>();
        List<ManagedFutureTask<T>> futures = new ArrayList<>(tasks.size());
        try {
            for (Callable<T> task : tasks) {
                futures.add(submitTask(task, null, null, completed));
            }
            return awaitFirstSuccess(futures, completed, timeoutNanos, timed);
        } finally {
            for (ManagedFutureTask<T> future : futures) {
                future.cancel(true);
            }
        }
    }

    /** Takes completions until one task succeeds; records the last failure otherwise. */
    private <T> T awaitFirstSuccess(List<ManagedFutureTask<T>> futures,
            BlockingQueue<ManagedFutureTask<T>> completed, long timeoutNanos, boolean timed)
            throws InterruptedException, ExecutionException, TimeoutException {
        long deadline = timed ? System.nanoTime() + timeoutNanos : 0;
        long remaining = timeoutNanos;
        ExecutionException failure = null;
        for (int taken = 0; taken < futures.size(); taken++) {
            ManagedFutureTask<T> future = timed
                    ? completed.poll(remaining, TimeUnit.NANOSECONDS)
                    : completed.take();
            if (future == null) {
                throw new TimeoutException("invokeAny: no task completed successfully within the timeout");
            }
            if (timed) {
                remaining = deadline - System.nanoTime();
            }
            try {
                return future.get();
            } catch (ExecutionException e) {
                failure = e;
            }
        }
        throw failure != null ? failure
                : new ExecutionException("invokeAny: no task completed successfully", null);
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
     *
     * <p>Each dependent stage action runs under the thread context of the code that
     * creates the stage, every context type propagated or cleared per this executor's
     * definition (spec javadoc of {@link ManagedExecutorService}). The async variants
     * capture at creation through {@link #defaultExecutor()}; the inline variants wrap
     * their action here. An action that already carries a context keeps it, and an action
     * implementing {@link ManagedTask} is refused with {@link IllegalArgumentException}.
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

        // --- inline dependent stages: the action is wrapped with the creation context ---

        @Override
        public <U> CompletableFuture<U> thenApply(Function<? super T, ? extends U> fn) {
            return super.thenApply(wrapFunction(fn));
        }

        @Override
        public CompletableFuture<Void> thenAccept(Consumer<? super T> action) {
            return super.thenAccept(wrapConsumer(action));
        }

        @Override
        public CompletableFuture<Void> thenRun(Runnable action) {
            return super.thenRun(wrapRunnable(action));
        }

        @Override
        public <U, V> CompletableFuture<V> thenCombine(CompletionStage<? extends U> other,
                BiFunction<? super T, ? super U, ? extends V> fn) {
            return super.thenCombine(other, wrapBiFunction(fn));
        }

        @Override
        public <U> CompletableFuture<Void> thenAcceptBoth(CompletionStage<? extends U> other,
                BiConsumer<? super T, ? super U> action) {
            return super.thenAcceptBoth(other, wrapBiConsumer(action));
        }

        @Override
        public CompletableFuture<Void> runAfterBoth(CompletionStage<?> other, Runnable action) {
            return super.runAfterBoth(other, wrapRunnable(action));
        }

        @Override
        public <U> CompletableFuture<U> applyToEither(CompletionStage<? extends T> other, Function<? super T, U> fn) {
            return super.applyToEither(other, wrapFunction(fn));
        }

        @Override
        public CompletableFuture<Void> acceptEither(CompletionStage<? extends T> other, Consumer<? super T> action) {
            return super.acceptEither(other, wrapConsumer(action));
        }

        @Override
        public CompletableFuture<Void> runAfterEither(CompletionStage<?> other, Runnable action) {
            return super.runAfterEither(other, wrapRunnable(action));
        }

        @Override
        public <U> CompletableFuture<U> thenCompose(Function<? super T, ? extends CompletionStage<U>> fn) {
            return super.thenCompose(wrapFunction(fn));
        }

        @Override
        public CompletableFuture<T> exceptionally(Function<Throwable, ? extends T> fn) {
            return super.exceptionally(wrapFunction(fn));
        }

        @Override
        public <U> CompletableFuture<U> handle(BiFunction<? super T, Throwable, ? extends U> fn) {
            return super.handle(wrapBiFunction(fn));
        }

        @Override
        public CompletableFuture<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
            return super.whenComplete(wrapBiConsumer(action));
        }

        @Override
        public CompletableFuture<T> exceptionallyCompose(Function<Throwable, ? extends CompletionStage<T>> fn) {
            return super.exceptionallyCompose(wrapFunction(fn));
        }

        // --- async dependent stages: the creation-time capture already happens through
        // the default executor; only the ManagedTask rejection is added here ---

        @Override
        public <U> CompletableFuture<U> thenApplyAsync(Function<? super T, ? extends U> fn) {
            return super.thenApplyAsync(rejectManagedTask(fn));
        }

        @Override
        public CompletableFuture<Void> thenAcceptAsync(Consumer<? super T> action) {
            return super.thenAcceptAsync(rejectManagedTask(action));
        }

        @Override
        public CompletableFuture<Void> thenRunAsync(Runnable action) {
            return super.thenRunAsync(rejectManagedTask(action));
        }

        @Override
        public <U, V> CompletableFuture<V> thenCombineAsync(CompletionStage<? extends U> other,
                BiFunction<? super T, ? super U, ? extends V> fn) {
            return super.thenCombineAsync(other, rejectManagedTask(fn));
        }

        @Override
        public <U> CompletableFuture<Void> thenAcceptBothAsync(CompletionStage<? extends U> other,
                BiConsumer<? super T, ? super U> action) {
            return super.thenAcceptBothAsync(other, rejectManagedTask(action));
        }

        @Override
        public CompletableFuture<Void> runAfterBothAsync(CompletionStage<?> other, Runnable action) {
            return super.runAfterBothAsync(other, rejectManagedTask(action));
        }

        @Override
        public <U> CompletableFuture<U> applyToEitherAsync(CompletionStage<? extends T> other, Function<? super T, U> fn) {
            return super.applyToEitherAsync(other, rejectManagedTask(fn));
        }

        @Override
        public CompletableFuture<Void> acceptEitherAsync(CompletionStage<? extends T> other, Consumer<? super T> action) {
            return super.acceptEitherAsync(other, rejectManagedTask(action));
        }

        @Override
        public CompletableFuture<Void> runAfterEitherAsync(CompletionStage<?> other, Runnable action) {
            return super.runAfterEitherAsync(other, rejectManagedTask(action));
        }

        @Override
        public <U> CompletableFuture<U> thenComposeAsync(Function<? super T, ? extends CompletionStage<U>> fn) {
            return super.thenComposeAsync(rejectManagedTask(fn));
        }

        @Override
        public CompletableFuture<T> exceptionallyAsync(Function<Throwable, ? extends T> fn) {
            return super.exceptionallyAsync(rejectManagedTask(fn));
        }

        @Override
        public <U> CompletableFuture<U> handleAsync(BiFunction<? super T, Throwable, ? extends U> fn) {
            return super.handleAsync(rejectManagedTask(fn));
        }

        @Override
        public CompletableFuture<T> whenCompleteAsync(BiConsumer<? super T, ? super Throwable> action) {
            return super.whenCompleteAsync(rejectManagedTask(action));
        }

        @Override
        public CompletableFuture<T> exceptionallyComposeAsync(Function<Throwable, ? extends CompletionStage<T>> fn) {
            return super.exceptionallyComposeAsync(rejectManagedTask(fn));
        }

        // --- action wrapping ---

        /** The spec refusal: a completion stage action must not implement {@link ManagedTask}. */
        private static <A> A rejectManagedTask(A action) {
            if (action instanceof ManagedTask) {
                throw new IllegalArgumentException(
                        "a completion stage action must not implement ManagedTask: " + action);
            }
            return action;
        }

        /** An action that already carries a captured context keeps it (spec javadoc). */
        private static boolean preContextualized(Object action) {
            return action instanceof ContextualTask || action instanceof ContextualProxy;
        }

        private <A, R> Function<A, R> wrapFunction(Function<? super A, ? extends R> fn) {
            rejectManagedTask(fn);
            if (preContextualized(fn)) {
                return fn::apply;
            }
            ContextCapture.CapturedContext captured = executor.captureContext();
            return value -> {
                ContextCapture.Restorer restorer = captured.begin();
                try {
                    return fn.apply(value);
                } finally {
                    restorer.endContext();
                }
            };
        }

        private <A> Consumer<A> wrapConsumer(Consumer<? super A> action) {
            rejectManagedTask(action);
            if (preContextualized(action)) {
                return action::accept;
            }
            ContextCapture.CapturedContext captured = executor.captureContext();
            return value -> {
                ContextCapture.Restorer restorer = captured.begin();
                try {
                    action.accept(value);
                } finally {
                    restorer.endContext();
                }
            };
        }

        private Runnable wrapRunnable(Runnable action) {
            rejectManagedTask(action);
            if (preContextualized(action)) {
                return action;
            }
            ContextCapture.CapturedContext captured = executor.captureContext();
            return () -> {
                ContextCapture.Restorer restorer = captured.begin();
                try {
                    action.run();
                } finally {
                    restorer.endContext();
                }
            };
        }

        private <A, B, R> BiFunction<A, B, R> wrapBiFunction(BiFunction<? super A, ? super B, ? extends R> fn) {
            rejectManagedTask(fn);
            if (preContextualized(fn)) {
                return fn::apply;
            }
            ContextCapture.CapturedContext captured = executor.captureContext();
            return (a, b) -> {
                ContextCapture.Restorer restorer = captured.begin();
                try {
                    return fn.apply(a, b);
                } finally {
                    restorer.endContext();
                }
            };
        }

        private <A, B> BiConsumer<A, B> wrapBiConsumer(BiConsumer<? super A, ? super B> action) {
            rejectManagedTask(action);
            if (preContextualized(action)) {
                return action::accept;
            }
            ContextCapture.CapturedContext captured = executor.captureContext();
            return (a, b) -> {
                ContextCapture.Restorer restorer = captured.begin();
                try {
                    action.accept(a, b);
                } finally {
                    restorer.endContext();
                }
            };
        }
    }
}
