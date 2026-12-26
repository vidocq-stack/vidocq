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
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import jakarta.enterprise.concurrent.Trigger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * H3 (PLAN.md): the {@link ManagedScheduledExecutorService}. The whole
 * {@link ExecutorService} and {@link ManagedExecutorService} contract delegates to an
 * internal {@link HuygensManagedExecutorService} (virtual threads, context capture);
 * the scheduling itself runs on a single daemon virtual thread pulling a
 * {@link DelayQueue} and submitting due tasks to that executor. Each task captures the
 * thread context once, at {@code schedule()} time, and carries it to every run.
 *
 * <p>Lifecycle: the application server manages it (Jakarta Concurrency 3.1, provider
 * requirements), so the {@link ExecutorService} lifecycle methods — {@code close()} included —
 * throw {@link IllegalStateException}; the container-internal path is the {@code *Container}
 * methods, reached by the CDI disposer. Container shutdown follows the four steps of spec 3.1
 * section 3.2: new submissions are rejected, submitted tasks that are not running are cancelled,
 * running task threads are interrupted, and every registered {@link ManagedTaskListener} is
 * invoked. {@link #shutdownNowContainer()} additionally interrupts the scheduler thread and
 * returns the drained tasks. Sub-millisecond periods are rounded to milliseconds (wall-clock
 * scheduling, since {@link Trigger} works with {@link Date}).
 */
public final class HuygensManagedScheduledExecutorService implements ManagedScheduledExecutorService {

    private final HuygensManagedExecutorService core;
    private final ContextCapture contextCapture;
    private final Map<String, ContextTreatment> treatments;
    private final DelayQueue<HuygensScheduledFuture<?>> queue = new DelayQueue<>();
    private final Thread scheduler;
    private volatile boolean accepting = true;

    public HuygensManagedScheduledExecutorService() {
        this(ContextCapture.discover());
    }

    public HuygensManagedScheduledExecutorService(ContextCapture contextCapture) {
        this(contextCapture, Map.of());
    }

    /**
     * A scheduled executor whose captures honor per-type treatments (PLAN.md point 2):
     * the {@code context} attribute of a definition names the {@code ContextService}
     * whose propagated/cleared/unchanged lists apply to its tasks.
     */
    public HuygensManagedScheduledExecutorService(ContextCapture contextCapture,
            Map<String, ContextTreatment> treatments) {
        this(contextCapture, treatments, io.vidocq.huygens.core.Huygens.Tuning.NONE);
    }

    /**
     * A scheduled executor with the tuning attributes of a definition ({@code maxAsync},
     * {@code hungTaskThresholdMillis}), applied by the core executor every task runs through.
     */
    public HuygensManagedScheduledExecutorService(ContextCapture contextCapture,
            Map<String, ContextTreatment> treatments, io.vidocq.huygens.core.Huygens.Tuning tuning) {
        this.contextCapture = contextCapture;
        this.treatments = Map.copyOf(treatments);
        this.core = new HuygensManagedExecutorService(contextCapture, treatments, tuning);
        // the submissions this facade delegates to the core name this facade in the listener
        // callbacks — the executor the application submitted to (audit violation H, row G1)
        this.core.listenerExecutor(this);
        this.scheduler = Thread.ofVirtual().name("huygens-scheduler").unstarted(this::schedulerLoop);
        this.scheduler.start();
    }

    boolean isAccepting() {
        return accepting;
    }

    void enqueue(HuygensScheduledFuture<?> task) {
        if (!queue.offer(task)) {
            throw new RejectedExecutionException("scheduler queue is full");
        }
    }

    @SuppressWarnings("java:S899") // best-effort removal: the task may already have been polled by the scheduler
    void remove(HuygensScheduledFuture<?> task) {
        queue.remove(task);
    }

    private void schedulerLoop() {
        try {
            while (true) {
                HuygensScheduledFuture<?> task = queue.poll(50, TimeUnit.MILLISECONDS);
                if (task == null) {
                    if (!accepting && queue.isEmpty()) {
                        core.shutdownContainer();
                        return;
                    }
                } else if (!task.isCancelled() && !task.isDone()) {
                    executeTask(task);
                }
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            core.shutdownNowContainer();
        }
    }

    private void executeTask(HuygensScheduledFuture<?> task) {
        try {
            core.execute(task);
        } catch (RejectedExecutionException _) {
            task.cancel(false);
        }
    }

    // --- scheduling ------------------------------------------------------------------

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        return scheduleInternal(command, null, null, unit.toMillis(delay), 0, false);
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
        return scheduleInternal(null, callable, null, unit.toMillis(delay), 0, false);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period,
            TimeUnit unit) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(unit, "unit");
        if (period <= 0) {
            // JDK 25 ScheduledExecutorService.scheduleAtFixedRate: "IllegalArgumentException - if
            // period less than or equal to zero" — checked on the given value, before the
            // sub-millisecond rounding to milliseconds below.
            throw new IllegalArgumentException("period must be greater than zero: " + period);
        }
        return scheduleInternal(command, null, null, unit.toMillis(initialDelay), unit.toMillis(period), true);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
            TimeUnit unit) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(unit, "unit");
        if (delay <= 0) {
            // JDK 25 ScheduledExecutorService.scheduleWithFixedDelay: "IllegalArgumentException -
            // if delay less than or equal to zero".
            throw new IllegalArgumentException("delay must be greater than zero: " + delay);
        }
        return scheduleInternal(command, null, null, unit.toMillis(initialDelay), unit.toMillis(delay), false);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, Trigger trigger) {
        return scheduleInternal(command, null, Objects.requireNonNull(trigger, "trigger"), 0, 0, false);
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, Trigger trigger) {
        return scheduleInternal(null, callable, Objects.requireNonNull(trigger, "trigger"), 0, 0, false);
    }

    private <V> HuygensScheduledFuture<V> scheduleInternal(Runnable runnable, Callable<V> callable,
            Trigger trigger, long initialDelayMillis, long periodMillis, boolean fixedRate) {
        if (!accepting) {
            throw new RejectedExecutionException("scheduler is shut down");
        }
        Object task = callable != null ? callable : runnable;
        Objects.requireNonNull(task, "task");
        if (trigger == null && periodMillis < 0) {
            throw new IllegalArgumentException("period must not be negative");
        }
        ManagedTaskListener listener = null;
        String identityName = null;
        Map<String, String> props = Map.of();
        if (task instanceof ManagedTask managedTask) {
            listener = managedTask.getManagedTaskListener();
            var executionProperties = managedTask.getExecutionProperties();
            if (executionProperties != null) {
                props = executionProperties;
                identityName = props.get(ManagedTask.IDENTITY_NAME);
            }
        }
        var captured = contextCapture.capture(props, treatments);
        var repeating = trigger != null || periodMillis > 0;
        if (repeating && trigger == null && periodMillis <= 0) {
            throw new IllegalArgumentException("period must be greater than zero");
        }
        var future = new HuygensScheduledFuture<V>(this, runnable, callable, captured, listener, identityName,
                new HuygensScheduledFuture.ScheduleSpec(trigger, periodMillis, fixedRate, new Date()));
        future.scheduleFirst(initialDelayMillis);
        if (listener != null) {
            listener.taskSubmitted(future, this, task);
        }
        return future;
    }

    // --- ExecutorService, delegated to the core -------------------------------------------------

    @Override
    public void execute(Runnable command) {
        core.execute(command);
    }

    // --- ExecutorService lifecycle: forbidden to applications -------------------------
    //
    // Jakarta Concurrency 3.1, "Jakarta EE Product Provider Requirements" for
    // ManagedScheduledExecutorService: the lifecycle is managed by the application
    // server, so every lifecycle operation throws IllegalStateException. The
    // container-internal shutdown path is the *Container methods below, reached by the
    // CDI disposer through Huygens.shutdownManagedScheduledExecutorService.

    private static final String LIFECYCLE_MANAGED =
            "the lifecycle of a ManagedScheduledExecutorService is managed by the application server"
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

    /**
     * Container-internal shutdown — the CDI disposer path, after spec 3.1 section 3.2
     * ("When a ManagedScheduledExecutorService instance is being shutdown by the Jakarta EE
     * Product Provider"): 1. all attempts to submit new tasks are rejected ({@code accepting}
     * rejects {@code schedule}; the delegate shutdown in step 3 rejects {@code execute},
     * {@code submit} and the {@code invoke} methods); 2. all submitted tasks that are not
     * running are cancelled, which invokes their registered listeners ({@code taskAborted}
     * then {@code taskDone} through {@link HuygensScheduledFuture#cancel(boolean)}); 3. all
     * running task threads are interrupted; 4. every registered listener is invoked — steps
     * 2 and 3 together notify the listeners of the cancelled, interrupted and completed
     * tasks.
     */
    public void shutdownContainer() {
        accepting = false;
        // snapshot iteration: cancel() removes the task from the live queue mid-walk
        for (Object task : queue.toArray()) {
            ((HuygensScheduledFuture<?>) task).cancel(false);
        }
        queue.clear();
        List<Runnable> neverRan = core.shutdownNowContainer();
        // a task polled by the scheduler but never started on the delegate is cancelled too,
        // so its Future terminates (invariant L1: every Future terminates at shutdown)
        for (Runnable drained : neverRan) {
            if (drained instanceof HuygensScheduledFuture<?> future) {
                future.cancel(false);
            }
        }
    }

    /** Container-internal immediate shutdown: cancels everything and interrupts. */
    public List<Runnable> shutdownNowContainer() {
        accepting = false;
        List<Runnable> drained = new ArrayList<>();
        // DelayQueue.poll() only returns expired elements: snapshot the whole queue so the tasks
        // still waiting for their delay are drained and cancelled too (BUG-20261225-01).
        for (Object task : queue.toArray()) {
            var future = (HuygensScheduledFuture<?>) task;
            future.cancel(false);
            drained.add(future);
        }
        queue.clear();
        scheduler.interrupt();
        var running = core.shutdownNowContainer();
        drained.addAll(running);
        return drained;
    }

    /** Container-internal state probe — the CDI disposer path. */
    public boolean isShutdownContainer() {
        return !accepting;
    }

    /** Container-internal state probe — the CDI disposer path. */
    public boolean isTerminatedContainer() {
        return !accepting && queue.isEmpty() && !scheduler.isAlive() && core.isTerminatedContainer();
    }

    /** Container-internal termination wait — the CDI disposer path. */
    public boolean awaitTerminationContainer(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        long deadline = System.nanoTime() + nanos;
        scheduler.join(Math.max(1, nanos / 1_000_000));
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return isTerminatedContainer();
        }
        return core.awaitTerminationContainer(remaining, TimeUnit.NANOSECONDS) && !scheduler.isAlive();
    }

    /**
     * Application-facing {@link ExecutorService#close()}: a lifecycle operation like the
     * methods above, it throws {@link IllegalStateException} (Jakarta Concurrency 3.1,
     * provider requirements — "All lifecycle operations … will throw a
     * java.lang.IllegalStateException exception", non-exhaustive list; the container-internal
     * shutdown path is {@link #shutdownContainer()}, reached by the CDI disposer through
     * {@code Huygens.shutdownManagedScheduledExecutorService}).
     */
    @Override
    public void close() {
        throw new IllegalStateException(LIFECYCLE_MANAGED);
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
        return core.submit(task);
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
        return core.submit(task, result);
    }

    @Override
    public Future<?> submit(Runnable task) {
        return core.submit(task);
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) throws InterruptedException {
        return core.invokeAll(tasks);
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException {
        return core.invokeAll(tasks, timeout, unit);
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks) throws InterruptedException, ExecutionException {
        return core.invokeAny(tasks);
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return core.invokeAny(tasks, timeout, unit);
    }

    // --- ManagedExecutorService, delegated to the core ------------------------------------------------

    @Override
    public <U> CompletableFuture<U> completedFuture(U value) {
        return core.completedFuture(value);
    }

    @Override
    public <U> CompletionStage<U> completedStage(U value) {
        return core.completedStage(value);
    }

    @Override
    public <U> CompletableFuture<U> failedFuture(Throwable ex) {
        return core.failedFuture(ex);
    }

    @Override
    public <U> CompletionStage<U> failedStage(Throwable ex) {
        return core.failedStage(ex);
    }

    @Override
    public <T> CompletableFuture<T> copy(CompletableFuture<T> stage) {
        return core.copy(stage);
    }

    @Override
    public <T> CompletionStage<T> copy(CompletionStage<T> stage) {
        return core.copy(stage);
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
        return core.newIncompleteFuture();
    }

    @Override
    public CompletableFuture<Void> runAsync(Runnable runnable) {
        return core.runAsync(runnable);
    }

    @Override
    public <U> CompletableFuture<U> supplyAsync(Supplier<U> supplier) {
        return core.supplyAsync(supplier);
    }

    @Override
    public ContextService getContextService() {
        return core.getContextService();
    }
}
