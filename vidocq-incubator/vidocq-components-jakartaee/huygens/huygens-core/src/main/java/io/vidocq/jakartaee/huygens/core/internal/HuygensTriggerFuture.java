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

import jakarta.enterprise.concurrent.SkippedException;
import jakarta.enterprise.concurrent.Trigger;
import java.util.Date;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The trigger-based task of the managed scheduled executor service of Huygens: a
 * {@link HuygensRecurringFuture} whose runs are driven by a {@link Trigger}. The trigger
 * computes the next run time after each run ({@code getNextRunTime}); returning
 * {@code null} ends the series, and throwing ends it exceptionally. Before each run, the
 * trigger decides whether to skip it ({@code skipRun}); a skipped run fires
 * {@code taskAborted} and {@code taskDone}, and {@code get()} waiting on it throws a
 * {@link SkippedException}. A run that throws does not end the series.
 * <p>
 * {@code get()} waits for the run current or next at the moment of the call and returns
 * its result or failure, unlike the periodic future whose {@code get()} waits for the
 * whole series. When the series ends, {@code get()} returns the last result or throws
 * the failure that ended it. The outcome of the run current or next is held in a single
 * {@link CompletableFuture}, replaced after each run or skip: every waiter of the same
 * run receives the same outcome, and nothing accumulates when nobody calls {@code get()}.
 * <p>
 * Every run sees the context of the scheduling thread, captured when the task was
 * scheduled, and takes no permit of the maxAsync bound. The lifecycle events follow the
 * runs: {@code taskSubmitted} when the task is scheduled and again for the next run,
 * {@code taskStarting} and {@code taskDone} for each run that happens,
 * {@code taskAborted} and {@code taskDone} for each skipped run. The skip decision and
 * the computation of the next run time after a skip run on an executor thread, inside
 * the captured context, never on the single timer thread.
 */
public final class HuygensTriggerFuture<V> extends HuygensRecurringFuture<V> {

    private final Trigger trigger;
    // The wall-clock time at which schedule() was called, passed to the trigger.
    private final Date scheduledAt;
    // The wall-clock time of the run the timer is armed for.
    private final AtomicReference<Date> scheduledInstant = new AtomicReference<>();
    // The last execution, passed to the trigger after each run or skip.
    private final AtomicReference<HuygensLastExecution> lastExecution = new AtomicReference<>();
    // The result of the last run, returned by get() when the series ends normally.
    private final AtomicReference<V> lastResult = new AtomicReference<>();
    // The outcome of the last run or skip: what get() reports once the series has ended.
    private final AtomicReference<RunOutcome<V>> lastOutcome = new AtomicReference<>();
    // Completed with the outcome of the run current or next at the moment of the call,
    // then replaced by a fresh future. A null outcome means the series is over.
    private final AtomicReference<CompletableFuture<RunOutcome<V>>> current =
            new AtomicReference<>(new CompletableFuture<>());
    // While the run thread notifies the listener events that end a run (taskDone,
    // taskAborted), a get() from THAT thread returns the outcome in notified instead
    // of waiting on current, which is not completed yet or already the next run.
    private final AtomicReference<Thread> notifying = new AtomicReference<>();
    private final AtomicReference<RunOutcome<V>> notified = new AtomicReference<>();

    public HuygensTriggerFuture(Runnable runnable, HuygensContextService context,
            HuygensScheduledExecutor owner, Trigger trigger) {
        super(runnable, null, context, owner);
        this.trigger = trigger;
        this.scheduledAt = new Date();
    }

    public HuygensTriggerFuture(Callable<V> callable, HuygensContextService context,
            HuygensScheduledExecutor owner, Trigger trigger) {
        super(callable, context, owner);
        this.trigger = trigger;
        this.scheduledAt = new Date();
    }

    /**
     * Computes the first run time and arms the timer; called by the executor on the
     * scheduling thread. The submission is notified exactly once, before the trigger
     * is consulted: a null answer fires taskDone and completes the future immediately,
     * a failure fires taskAborted then taskDone and completes it exceptionally.
     */
    @SuppressWarnings("java:S1181") // A trigger that throws an Error must end the series exceptionally.
    void start() {
        taskSubmitted(owner());
        if (isDone()) {
            // Cancelled during the submission notification: the trigger is not
            // consulted and the future is not armed.
            return;
        }
        Date next;
        try {
            next = trigger.getNextRunTime(null, scheduledAt);
        } catch (Throwable t) {
            fireAbortedAndDone(t);
            endSeriesExceptionally(t);
            return;
        }
        if (next == null) {
            fireDone(null);
            endSeries();
            return;
        }
        arm(next, false);
    }

    /**
     * Arms the timer for the given run time. When {@code notifySubmission} is true,
     * the submission of this run is notified after the cancellation check, so a
     * cancellation landing while the trigger computed the next run time notifies
     * nothing after the done of the series.
     */
    private void arm(Date next, boolean notifySubmission) {
        if (isDone()) {
            // Cancelled while the trigger computed the next run time: the series is stopped.
            return;
        }
        scheduledInstant.set(next);
        long delayMillis = next.getTime() - System.currentTimeMillis();
        long delayNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, delayMillis));
        dueNanos = System.nanoTime() + delayNanos;
        // A fresh slot for this run: a cancellation before its start notifies
        // taskAborted and taskDone, and no submission is notified once the series is done.
        runDoneFired.set(false);
        if (isDone()) {
            return;
        }
        if (notifySubmission) {
            taskSubmitted(owner());
            if (isDone()) {
                // Cancelled during the submission notification: the timer is not armed.
                return;
            }
        }
        armTimer(delayNanos);
    }

    @Override
    protected void onDue() {
        // Always dispatch to an executor thread: the skip decision and the next run time
        // are computed inside the captured context, never on the single timer thread.
        owner().executeUnbounded(this::run);
    }

    @Override
    @SuppressWarnings("java:S1181") // A trigger that throws an Error must skip the run and advance the series.
    protected void runInContext() {
        Date due = scheduledInstant.get();
        boolean skip;
        Throwable skipFailure = null;
        try {
            skip = trigger.skipRun(lastExecution.get(), due);
        } catch (Throwable t) {
            skip = true;
            skipFailure = t;
        }
        if (skip) {
            handleSkip(due, skipFailure);
        } else {
            runTask();
        }
    }

    /** The run was skipped: the events fire, get() throws a SkippedException, the trigger advances. */
    private void handleSkip(Date due, Throwable skipFailure) {
        SkippedException skipped = skipFailure != null
                ? new SkippedException(skipFailure)
                : new SkippedException();
        RunOutcome<V> outcome = new RunOutcome<>(null, skipFailure, true);
        // Fire taskAborted and taskDone with the outcome visible to a get() from the
        // listener thread: it returns the skipped run's outcome instead of hanging.
        notifying.set(Thread.currentThread());
        notified.set(outcome);
        try {
            if (listener != null) {
                fire(() -> listener.taskAborted(this, owner(), task, skipped));
            }
            fireDone(skipped);
        } finally {
            notifying.set(null);
            notified.set(null);
        }
        // The run never happened: runStart and runEnd are the later of now and the
        // scheduled instant, so a trigger that dereferences getRunEnd (CronTrigger)
        // does not fail and the series advances.
        Date runTime = endOf(due, new Date());
        lastResult.set(null);
        lastExecution.set(new HuygensLastExecution(task, null, due, runTime, runTime));
        completeCurrent(outcome);
        computeNext();
    }

    /** One run of the task, inside the captured context: starting, task, done, next. */
    @SuppressWarnings("java:S1181") // A task that throws an Error must complete the run and advance the series.
    private void runTask() {
        fireStarting();
        if (isDone()) {
            // Cancelled during taskStarting: the task does not run.
            return;
        }
        // The clock of the timer and the wall clock differ by a few ms: the run start
        // and run end are never before the scheduled instant.
        Date scheduled = scheduledInstant.get();
        Date runStart = new Date();
        if (runStart.before(scheduled)) {
            runStart = scheduled;
        }
        Object result = null;
        Throwable error = null;
        try {
            result = executeTask();
        } catch (Throwable t) {
            error = t;
        }
        Date runEnd = endOf(scheduled, new Date());
        if (runEnd.before(runStart)) {
            runEnd = runStart;
        }
        @SuppressWarnings("unchecked")
        V value = (V) result;
        RunOutcome<V> outcome = error == null
                ? new RunOutcome<>(value, null, false)
                : new RunOutcome<>(null, error, false);
        // Fire taskDone with the outcome visible to a get() from the listener thread:
        // it returns that run's result or failure instead of hanging on current.
        notifying.set(Thread.currentThread());
        notified.set(outcome);
        try {
            fireDone(error);
        } finally {
            notifying.set(null);
            notified.set(null);
        }
        lastResult.set(error == null ? value : null);
        lastExecution.set(new HuygensLastExecution(task, error == null ? result : null, scheduled, runStart, runEnd));
        completeCurrent(outcome);
        computeNext();
    }

    /**
     * The end of a run or of a skip: strictly after the scheduled instant. The timer may
     * fire a few ms before the wall clock reaches it, and {@code CronTrigger} answers an
     * end that falls on that very second with the same instant, which would run twice.
     */
    static Date endOf(Date scheduled, Date now) {
        return now.after(scheduled) ? now : new Date(scheduled.getTime() + 1);
    }

    /** Runs the task: a Runnable returns null, a Callable returns its result. */
    private Object executeTask() throws Exception {
        if (task instanceof Runnable runnable) {
            runnable.run();
            return null;
        }
        if (task instanceof Callable<?> callable) {
            return callable.call();
        }
        throw new IllegalStateException("Unknown task type: " + task);
    }

    @Override
    protected void onContextFailure(Throwable failure) {
        // The context could not be applied: the run never happened. Fire taskDone
        // with the outcome visible to a get() from the listener thread, record the
        // failure for get(), and let the trigger advance like after a run that threw.
        RunOutcome<V> outcome = new RunOutcome<>(null, failure, false);
        Date scheduled = scheduledInstant.get();
        Date runTime = endOf(scheduled, new Date());
        lastResult.set(null);
        lastExecution.set(new HuygensLastExecution(task, null, scheduled, runTime, runTime));
        notifying.set(Thread.currentThread());
        notified.set(outcome);
        try {
            fireDone(failure);
        } finally {
            notifying.set(null);
            notified.set(null);
        }
        completeCurrent(outcome);
        computeNext();
    }

    /** Completes the run current or next with its outcome, then replaces it. */
    private void completeCurrent(RunOutcome<V> outcome) {
        lastOutcome.set(outcome);
        CompletableFuture<RunOutcome<V>> finished = current.getAndSet(new CompletableFuture<>());
        finished.complete(outcome);
    }

    /** Calls the trigger for the next run time and arms the timer, or ends the series. */
    @SuppressWarnings("java:S1181") // A trigger that throws an Error must end the series exceptionally.
    private void computeNext() {
        if (isDone()) {
            // Cancelled during the run: the series is stopped.
            return;
        }
        Date next;
        try {
            next = trigger.getNextRunTime(lastExecution.get(), scheduledAt);
        } catch (Throwable t) {
            endSeriesExceptionally(t);
            return;
        }
        if (next == null) {
            endSeries();
            return;
        }
        arm(next, true);
    }

    /** Ends the series normally: get() returns the last result. */
    private void endSeries() {
        set(lastResult.get());
        current.get().complete(null);
    }

    /** Ends the series exceptionally: get() throws an ExecutionException with that cause. */
    private void endSeriesExceptionally(Throwable failure) {
        setException(failure);
        current.get().complete(null);
    }

    /**
     * Waits for the run current or next at the moment of the call and returns its result
     * or failure. When the series has ended, returns the last result or throws the
     * failure that ended it.
     */
    @Override
    public V get() throws InterruptedException, ExecutionException {
        try {
            return get0(false, 0, null);
        } catch (TimeoutException cannotHappen) {
            throw new AssertionError(cannotHappen);
        }
    }

    @Override
    public V get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return get0(true, timeout, unit);
    }

    // awaiting is generic over one exception type, so the three are inferred as Exception and rethrown by the catch.
    @SuppressWarnings("java:S1130")
    private V get0(boolean timed, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        // A get() from the thread that is notifying the listener events that end a
        // run returns that run's outcome directly: current is not completed yet, or
        // already replaced by the next run.
        Thread notifyingThread = notifying.get();
        RunOutcome<V> notifiedOutcome = notified.get();
        if (Thread.currentThread() == notifyingThread && notifiedOutcome != null) {
            return notifiedOutcome.get();
        }
        CompletableFuture<RunOutcome<V>> pending = current.get();
        if (isDone()) {
            return seriesResult();
        }
        try {
            // The wait runs without a permit of the maxAsync bound when the current
            // thread holds one: a task of a bounded executor that blocks on this
            // future must give its permit back while it waits.
            return owner().awaiting(() -> awaitOutcome(pending, timed, timeout, unit));
        } catch (InterruptedException | ExecutionException | TimeoutException | CancellationException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** Waits on the outcome of the run current or next at the moment of the call. */
    private V awaitOutcome(CompletableFuture<RunOutcome<V>> pending, boolean timed, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        RunOutcome<V> outcome = timed ? pending.get(timeout, unit) : pending.get();
        if (outcome == null) {
            // The series ended or was cancelled while waiting: the future is already
            // complete, so this returns at once or throws the cancellation.
            return seriesResult();
        }
        return outcome.get();
    }

    /**
     * The result of a series that is over: the outcome of its last run or skip, or what
     * completed the future (the cancellation, or a failure of getNextRunTime).
     */
    private V seriesResult() throws InterruptedException, ExecutionException {
        RunOutcome<V> last = lastOutcome.get();
        if (state() == State.SUCCESS && last != null) {
            return last.get();
        }
        return super.get();
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        boolean cancelled = super.cancel(mayInterruptIfRunning);
        if (cancelled) {
            // Unblock the get() calls waiting on a run outcome: they read a null outcome
            // and super.get() throws the CancellationException.
            current.get().complete(null);
        }
        return cancelled;
    }

    /** The outcome of one run, consumed by {@link #get()}. */
    private record RunOutcome<V>(V value, Throwable failure, boolean skipped) {
        V get() throws ExecutionException {
            if (skipped) {
                throw new SkippedException(failure);
            }
            if (failure != null) {
                throw new ExecutionException(failure);
            }
            return value;
        }
    }
}
