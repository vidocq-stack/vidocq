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

import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The base of the recurring tasks of the managed scheduled executor service of Huygens:
 * the periodic tasks ({@link HuygensPeriodicFuture}) and the trigger-based tasks
 * ({@link HuygensTriggerFuture}). It holds the per-run logic shared by both: the timer
 * dispatch and re-arming, the run entry point on an executor thread with the captured
 * context applied, the {@link ManagedTaskListener} events, and the cancellation that
 * interrupts the running thread.
 * <p>
 * The runs never overlap: the next run is armed only after the current one ended. Every
 * run sees the context of the scheduling thread, captured when the task was scheduled,
 * and takes no permit of the maxAsync bound.
 */
public abstract sealed class HuygensRecurringFuture<V> extends HuygensScheduledFuture<V>
        permits HuygensPeriodicFuture, HuygensTriggerFuture {

    // The original task, for the listener events and the last execution.
    protected final Object task;
    // The context of the scheduling thread, captured once and applied to every run.
    protected final ContextCapture capture;
    // The listener of the task, for the per-run events: the one of the superclass
    // is private and guarded for a single run.
    protected final ManagedTaskListener listener;
    // The due time of the run the timer is armed for, in nanoTime.
    protected volatile long dueNanos;
    // The thread of the current run, interrupted by a cancel(true).
    protected final AtomicReference<Thread> runningThread = new AtomicReference<>();
    // The per-run guard of the taskDone event: reset at the start of each run and
    // tripped by a cancellation, so an in-flight run does not fire a second taskDone.
    protected final AtomicBoolean runDoneFired = new AtomicBoolean();

    protected HuygensRecurringFuture(Runnable runnable, V result, HuygensContextService context,
            HuygensScheduledExecutor owner) {
        super(runnable, result, context, owner);
        this.task = runnable;
        this.capture = context != null ? context.captureContext() : null;
        this.listener = runnable instanceof ManagedTask managed ? managed.getManagedTaskListener() : null;
    }

    protected HuygensRecurringFuture(Callable<V> callable, HuygensContextService context,
            HuygensScheduledExecutor owner) {
        super(callable, context, owner);
        this.task = callable;
        this.capture = context != null ? context.captureContext() : null;
        this.listener = callable instanceof ManagedTask managed ? managed.getManagedTaskListener() : null;
    }

    /**
     * The timer fired: if the due time has not been reached yet (an early wake-up),
     * re-arms for the remainder; otherwise delegates to {@link #onDue()}.
     */
    final void dispatch() {
        if (isDone()) {
            // Cancelled while waiting in the timer.
            return;
        }
        long due = dueNanos;
        long now = System.nanoTime();
        if (due - now > 0) {
            // An early wake-up: re-arm for the remainder of the delay.
            armTimer(due - now);
            return;
        }
        onDue();
    }

    /** The due time has been reached: the subclass decides to run or to skip. */
    protected abstract void onDue();

    /** Arms the timer for the next run; the delay is in nanoseconds. The caller sets dueNanos. */
    protected final void armTimer(long delayNanos) {
        long number = nextArmingNumber();
        try {
            timerFuture(number, owner().armTimer(this::dispatch, delayNanos));
        } catch (RuntimeException _) {
            // The timer is stopped: the executor was shut down and cancelled this future.
            cancel(false);
        }
    }

    /**
     * One run of the recurring task, on an executor thread, with the captured context
     * applied around the events and the task.
     */
    @Override
    @SuppressWarnings("java:S1181") // The future must complete exceptionally even when the context cannot be applied because of an Error.
    public final void run() {
        if (isDone()) {
            // Cancelled or failed while the dispatch was queued on the executor.
            return;
        }
        runDoneFired.set(false);
        if (isDone()) {
            // Cancelled between the first check and the reset of the per-run guard: the
            // cancellation already fired its events, the run does not happen.
            return;
        }
        runningThread.set(Thread.currentThread());
        try {
            if (capture != null) {
                capture.run(this::runInContext);
            } else {
                runInContext();
            }
        } catch (Throwable t) {
            // The context could not be applied (a snapshot begin() threw): the run
            // never happened. The subclass fires the events and completes the future.
            onContextFailure(t);
        } finally {
            runningThread.set(null);
        }
    }

    /** The run itself, inside the captured context: starting, task, done, next. */
    protected abstract void runInContext();

    /** The context could not be applied: the run never happened. */
    protected abstract void onContextFailure(Throwable failure);

    protected final void fireStarting() {
        if (listener != null) {
            fire(() -> listener.taskStarting(this, owner(), task));
        }
    }

    protected final void fireDone(Throwable error) {
        // A cancelled run leaves both events to cancel().
        if (listener != null && !isCancelled() && runDoneFired.compareAndSet(false, true)) {
            fire(() -> listener.taskDone(this, owner(), task, error));
        }
    }

    /**
     * Fires {@code taskAborted} and {@code taskDone} with the given error, once.
     * Used when the series ends before the first run: the trigger refused it
     * (a null next run time or a failure of getNextRunTime).
     */
    protected final void fireAbortedAndDone(Throwable error) {
        if (listener != null && runDoneFired.compareAndSet(false, true)) {
            fire(() -> listener.taskAborted(this, owner(), task, error));
            fire(() -> listener.taskDone(this, owner(), task, error));
        }
    }

    /** Runs the listener action, swallowing any failure it throws. */
    @SuppressWarnings("java:S1181") // A listener that throws, even an Error, must not break the task.
    protected final void fire(Runnable action) {
        try {
            action.run();
        } catch (Throwable _) {
            // A throwing listener must not break the task nor hang the get().
        }
    }

    @Override
    protected void fireCancelEvents() {
        // A successful cancel always fires taskAborted then taskDone, once: the per-run
        // guard is set so that the run in flight stays silent, but the cancellation
        // itself is never silent, even when the run already fired its taskDone (a
        // cancel from taskDone, between the end of a run and the re-arm).
        runDoneFired.set(true);
        if (listener != null) {
            CancellationException cause = new CancellationException();
            if (capture != null) {
                capture.run(() -> {
                    fire(() -> listener.taskAborted(this, owner(), task, cause));
                    fire(() -> listener.taskDone(this, owner(), task, cause));
                });
            } else {
                fire(() -> listener.taskAborted(this, owner(), task, cause));
                fire(() -> listener.taskDone(this, owner(), task, cause));
            }
        }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        boolean cancelled = super.cancel(mayInterruptIfRunning);
        if (cancelled) {
            // The cancellation already fired the aborted and done events: an in-flight
            // run must not fire a second taskDone.
            runDoneFired.set(true);
            if (mayInterruptIfRunning) {
                Thread thread = runningThread.get();
                if (thread != null) {
                    thread.interrupt();
                }
            }
        }
        return cancelled;
    }
}
