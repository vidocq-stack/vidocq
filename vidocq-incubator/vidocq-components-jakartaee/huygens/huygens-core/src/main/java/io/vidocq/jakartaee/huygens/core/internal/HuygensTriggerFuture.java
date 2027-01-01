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
    private volatile Date scheduledInstant;
    // The last execution, passed to the trigger after each run or skip.
    private volatile HuygensLastExecution lastExecution;
    // The result of the last run, returned by get() when the series ends normally.
    private volatile V lastResult;
    // The outcome of the last run or skip: what get() reports once the series has ended.
    private volatile RunOutcome<V> lastOutcome;
    // Completed with the outcome of the run current or next at the moment of the call,
    // then replaced by a fresh future. A null outcome means the series is over.
    private volatile CompletableFuture<RunOutcome<V>> current = new CompletableFuture<>();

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
     * scheduling thread. A null answer completes the future immediately; a failure
     * completes it exceptionally.
     */
    void start() {
        Date next;
        try {
            next = trigger.getNextRunTime(null, scheduledAt);
        } catch (Throwable t) {
            endSeriesExceptionally(t);
            return;
        }
        if (next == null) {
            endSeries();
            return;
        }
        arm(next);
    }

    /** Arms the timer for the given run time. */
    private void arm(Date next) {
        if (isDone()) {
            // Cancelled while the trigger computed the next run time: the series is stopped.
            return;
        }
        scheduledInstant = next;
        long delayMillis = next.getTime() - System.currentTimeMillis();
        long delayNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, delayMillis));
        dueNanos = System.nanoTime() + delayNanos;
        // A fresh slot for this run: a cancellation before its start notifies
        // taskAborted and taskDone, and no submission is notified once the series is done.
        runDoneFired.set(false);
        if (isDone()) {
            return;
        }
        taskSubmitted(owner());
        armTimer(delayNanos);
    }

    @Override
    protected void onDue() {
        // Always dispatch to an executor thread: the skip decision and the next run time
        // are computed inside the captured context, never on the single timer thread.
        owner().executeUnbounded(this::run);
    }

    @Override
    protected void runInContext() {
        Date due = scheduledInstant;
        boolean skip;
        Throwable skipFailure = null;
        try {
            skip = trigger.skipRun(lastExecution, due);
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
        if (listener != null) {
            fire(() -> listener.taskAborted(this, owner(), task, skipped));
        }
        fireDone(skipped);
        lastResult = null;
        lastExecution = new HuygensLastExecution(task, null, due, null, null);
        completeCurrent(new RunOutcome<>(null, skipFailure, true));
        computeNext();
    }

    /** One run of the task, inside the captured context: starting, task, done, next. */
    private void runTask() {
        fireStarting();
        // The clock of the timer and the wall clock differ by a few ms: the run start
        // and run end are never before the scheduled instant.
        Date scheduled = scheduledInstant;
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
        } finally {
            fireDone(error);
        }
        Date runEnd = new Date();
        if (runEnd.before(runStart)) {
            runEnd = runStart;
        }
        if (error == null) {
            @SuppressWarnings("unchecked")
            V value = (V) result;
            lastResult = value;
            lastExecution = new HuygensLastExecution(task, result, scheduled, runStart, runEnd);
            completeCurrent(new RunOutcome<>(value, null, false));
        } else {
            lastResult = null;
            lastExecution = new HuygensLastExecution(task, null, scheduled, runStart, runEnd);
            completeCurrent(new RunOutcome<>(null, error, false));
        }
        computeNext();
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
        // The context could not be applied: the run never happened. Record the failure
        // for get(), and let the trigger advance like after a run that threw.
        lastResult = null;
        lastExecution = new HuygensLastExecution(task, null, scheduledInstant, null, null);
        completeCurrent(new RunOutcome<>(null, failure, false));
        computeNext();
    }

    /** Completes the run current or next with its outcome, then replaces it. */
    private void completeCurrent(RunOutcome<V> outcome) {
        lastOutcome = outcome;
        CompletableFuture<RunOutcome<V>> finished = current;
        current = new CompletableFuture<>();
        finished.complete(outcome);
    }

    /** Calls the trigger for the next run time and arms the timer, or ends the series. */
    private void computeNext() {
        if (isDone()) {
            // Cancelled during the run: the series is stopped.
            return;
        }
        Date next;
        try {
            next = trigger.getNextRunTime(lastExecution, scheduledAt);
        } catch (Throwable t) {
            endSeriesExceptionally(t);
            return;
        }
        if (next == null) {
            endSeries();
            return;
        }
        arm(next);
    }

    /** Ends the series normally: get() returns the last result. */
    private void endSeries() {
        set(lastResult);
        current.complete(null);
    }

    /** Ends the series exceptionally: get() throws an ExecutionException with that cause. */
    private void endSeriesExceptionally(Throwable failure) {
        setException(failure);
        current.complete(null);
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
        CompletableFuture<RunOutcome<V>> pending = current;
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
        RunOutcome<V> last = lastOutcome;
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
            current.complete(null);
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
