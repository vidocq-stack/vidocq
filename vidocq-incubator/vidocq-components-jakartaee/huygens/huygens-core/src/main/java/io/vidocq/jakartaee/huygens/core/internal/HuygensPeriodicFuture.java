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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The periodic task (fixed rate or fixed delay) of the managed scheduled executor
 * service of Huygens: a {@link HuygensScheduledFuture} whose command runs again and
 * again. The runs never overlap: the next run is armed only after the current one
 * ended, by the executor thread that ran it. A late fixed-rate run starts at once; a
 * fixed-delay run starts one delay after the previous run ended. A run that throws
 * ends the series and completes the future exceptionally, so {@code get()} throws an
 * {@link java.util.concurrent.ExecutionException}; a cancellation stops the series.
 * Every run sees the context of the scheduling thread, captured when the task was
 * scheduled, and takes no permit of the maxAsync bound.
 * <p>
 * The lifecycle events of a task implementing {@link ManagedTask} follow the runs:
 * {@code taskStarting} and {@code taskDone} for each run, then {@code taskSubmitted}
 * again for the next one. The future itself is completed only when the series ends:
 * exceptionally on a failure, cancelled on a cancellation. The inherited
 * {@code getDelay} reads the timer future of the run currently armed.
 */
public final class HuygensPeriodicFuture extends HuygensScheduledFuture<Void> {

    private final Runnable command;
    // The context of the scheduling thread, captured once and applied to every run.
    private final ContextCapture capture;
    // The listener of the command, for the per-run events: the one of the superclass
    // is private and guarded for a single run.
    private final ManagedTaskListener listener;
    private final boolean fixedRate;
    private final long periodNanos;
    // The due time of the run the timer is armed for, in nanoTime.
    private volatile long dueNanos;
    // The thread of the current run, interrupted by a cancel(true).
    private volatile Thread runningThread;
    // The per-run guard of the taskDone event: reset at the start of each run and
    // tripped by a cancellation, so an in-flight run does not fire a second taskDone.
    private final AtomicBoolean runDoneFired = new AtomicBoolean();

    public HuygensPeriodicFuture(Runnable command, HuygensContextService context, HuygensScheduledExecutor owner,
            boolean fixedRate, long periodNanos) {
        super(command, null, context, owner);
        this.command = command;
        this.capture = context != null ? context.captureContext() : null;
        this.listener = command instanceof ManagedTask managed ? managed.getManagedTaskListener() : null;
        this.fixedRate = fixedRate;
        this.periodNanos = periodNanos;
    }

    /** Arms the first run; called by the executor on the scheduling thread. */
    void start(long initialDelayNanos) {
        dueNanos = System.nanoTime() + initialDelayNanos;
        timerFuture(owner().armTimer(this::dispatch, initialDelayNanos));
    }

    /**
     * The timer fired: runs the task on one of the executor's threads, without a
     * permit of the bound. A wake-up earlier than the due time re-arms for the
     * remainder.
     */
    void dispatch() {
        if (isDone()) {
            // Cancelled while waiting in the timer.
            return;
        }
        long due = dueNanos;
        long now = System.nanoTime();
        if (due - now > 0) {
            rearm(due - now);
            return;
        }
        owner().executeUnbounded(this::run);
    }

    /** Re-arms the dispatch for the remainder of the delay. */
    private void rearm(long delayNanos) {
        try {
            timerFuture(owner().armTimer(this::dispatch, delayNanos));
        } catch (RuntimeException e) {
            // The timer is stopped: the executor was shut down and cancelled this future.
            cancel(false);
        }
    }

    /**
     * One run of the periodic task, on an executor thread, with the captured context
     * applied around the events and the command.
     */
    @Override
    @SuppressWarnings("java:S1181") // The future must complete exceptionally even when the context cannot be applied because of an Error.
    public void run() {
        if (isDone()) {
            // Cancelled or failed while the dispatch was queued on the executor.
            return;
        }
        runDoneFired.set(false);
        runningThread = Thread.currentThread();
        try {
            if (capture != null) {
                capture.run(this::runInContext);
            } else {
                runInContext();
            }
        } catch (Throwable t) {
            // The context could not be applied (a snapshot begin() threw): the run
            // never happened. Complete the future exceptionally so that get() does not hang.
            fireDone(t);
            fail(t);
        } finally {
            runningThread = null;
        }
    }

    /** The run itself, inside the captured context: starting, command, done, next. */
    private void runInContext() {
        fireStarting();
        Throwable error = null;
        try {
            command.run();
        } catch (Throwable t) {
            error = t;
        } finally {
            fireDone(error);
        }
        if (error != null) {
            // A run that throws ends the series: get() throws an ExecutionException.
            fail(error);
            return;
        }
        if (isDone()) {
            // Cancelled during the run: the series is stopped.
            return;
        }
        armNext();
    }

    /**
     * Arms the next run, after the current one ended: the submission of the next run
     * is notified first, inside the captured context, then the timer is armed. A late
     * fixed-rate run starts at once.
     */
    private void armNext() {
        taskSubmitted(owner());
        long now = System.nanoTime();
        long nextDue = fixedRate ? dueNanos + periodNanos : now + periodNanos;
        long delay = nextDue - now;
        if (delay < 0) {
            delay = 0;
        }
        dueNanos = nextDue;
        try {
            timerFuture(owner().armTimer(this::dispatch, delay));
        } catch (RuntimeException e) {
            // The timer is stopped: the executor was shut down and cancelled this future.
            cancel(false);
        }
    }

    /** Ends the series with a failure: get() throws an ExecutionException. */
    private void fail(Throwable error) {
        setException(error);
    }

    private void fireStarting() {
        if (listener != null) {
            fire(() -> listener.taskStarting(this, owner(), command));
        }
    }

    private void fireDone(Throwable error) {
        if (listener != null && runDoneFired.compareAndSet(false, true)) {
            fire(() -> listener.taskDone(this, owner(), command, error));
        }
    }

    /** Runs the listener action, swallowing any failure it throws. */
    @SuppressWarnings("java:S1181") // A listener that throws, even an Error, must not break the task.
    private void fire(Runnable action) {
        try {
            action.run();
        } catch (Throwable _) {
            // A throwing listener must not break the task nor hang the get().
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
                Thread thread = runningThread;
                if (thread != null) {
                    thread.interrupt();
                }
            }
        }
        return cancelled;
    }
}
