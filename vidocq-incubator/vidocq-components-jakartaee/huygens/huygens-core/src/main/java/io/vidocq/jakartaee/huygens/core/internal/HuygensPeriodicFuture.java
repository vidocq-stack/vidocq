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

/**
 * The periodic task (fixed rate or fixed delay) of the managed scheduled executor
 * service of Huygens: a {@link HuygensRecurringFuture} whose command runs again and
 * again. The runs never overlap: the next run is armed only after the current one
 * ended, by the executor thread that ran it. A late fixed-rate run starts at once; a
 * fixed-delay run starts one delay after the previous run ended. A run that throws
 * ends the series and completes the future exceptionally, so {@code get()} throws an
 * {@link java.util.concurrent.ExecutionException}; a cancellation stops the series.
 * Every run sees the context of the scheduling thread, captured when the task was
 * scheduled, and takes no permit of the maxAsync bound.
 * <p>
 * The lifecycle events of a task implementing {@link jakarta.enterprise.concurrent.ManagedTask}
 * follow the runs: {@code taskStarting} and {@code taskDone} for each run, then
 * {@code taskSubmitted} again for the next one. The future itself is completed only
 * when the series ends: exceptionally on a failure, cancelled on a cancellation. The
 * inherited {@code getDelay} reads the timer future of the run currently armed.
 */
public final class HuygensPeriodicFuture extends HuygensRecurringFuture<Void> {

    private final Runnable command;
    private final boolean fixedRate;
    private final long periodNanos;

    public HuygensPeriodicFuture(Runnable command, HuygensContextService context, HuygensScheduledExecutor owner,
            boolean fixedRate, long periodNanos) {
        super(command, null, context, owner);
        this.command = command;
        this.fixedRate = fixedRate;
        this.periodNanos = periodNanos;
    }

    /** Arms the first run; called by the executor on the scheduling thread. */
    void start(long initialDelayNanos) {
        dueNanos = System.nanoTime() + initialDelayNanos;
        long number = nextArmingNumber();
        timerFuture(number, owner().armTimer(this::dispatch, initialDelayNanos));
    }

    @Override
    protected void onDue() {
        owner().executeUnbounded(this::run);
    }

    /**
     * One run of the periodic task, inside the captured context: starting, command,
     * done, next.
     */
    @Override
    @SuppressWarnings("java:S1181") // A command that throws an Error must end the series exceptionally.
    protected void runInContext() {
        fireStarting();
        if (isDone()) {
            // Cancelled during taskStarting: the command does not run.
            return;
        }
        Throwable error = null;
        try {
            command.run();
        } catch (Throwable t) {
            error = t;
        }
        if (error != null) {
            // A run that throws ends the series: complete the future BEFORE firing
            // taskDone, so a get() from the listener thread returns the failure
            // instead of hanging.
            fail(error);
            fireDone(error);
            return;
        }
        fireDone(null);
        if (isDone()) {
            // Cancelled during the run: the series is stopped.
            return;
        }
        armNext();
    }

    @Override
    protected void onContextFailure(Throwable failure) {
        // The context could not be applied: the run never happened, the series ends.
        // Complete the future BEFORE firing taskDone, so a get() from the listener
        // thread returns the failure instead of hanging.
        fail(failure);
        fireDone(failure);
    }

    /**
     * Arms the next run, after the current one ended: the submission of the next run
     * is notified first, inside the captured context, then the timer is armed. A late
     * fixed-rate run starts at once.
     */
    private void armNext() {
        // A fresh slot for the next run: a cancellation before its start notifies
        // taskAborted and taskDone, and the run in flight does not fire a second taskDone.
        runDoneFired.set(false);
        if (isDone()) {
            // Cancelled between the end of the run and the submission of the next one.
            return;
        }
        taskSubmitted(owner());
        if (isDone()) {
            // Cancelled during the submission notification: the timer is not armed.
            return;
        }
        long now = System.nanoTime();
        long nextDue = fixedRate ? dueNanos + periodNanos : now + periodNanos;
        long delay = nextDue - now;
        if (delay < 0) {
            delay = 0;
        }
        dueNanos = nextDue;
        armTimer(delay);
    }

    /** Ends the series with a failure: get() throws an ExecutionException. */
    private void fail(Throwable error) {
        setException(error);
    }
}
