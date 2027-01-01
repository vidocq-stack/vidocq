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
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.Trigger;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The {@link ManagedScheduledExecutorService} of Huygens: a {@link HuygensExecutor}
 * that also schedules one-shot and periodic tasks. A single virtual thread, the timer,
 * holds the delayed tasks and dispatches each of them to the executor when its delay
 * elapses: the task itself never runs on the timer thread, runs on one of the
 * executor's threads with the context of the scheduling thread, and takes no permit of
 * the maxAsync bound. The trigger-based tasks are driven by a {@link Trigger} that
 * computes each next run time.
 */
public final class HuygensScheduledExecutor extends HuygensExecutor implements ManagedScheduledExecutorService {

    // Only dispatches: the scheduled tasks run on the threads of the executor.
    private final ScheduledThreadPoolExecutor timer;

    public HuygensScheduledExecutor(String name, ExecutorSettings settings, ContextService context) {
        super(name, settings, context);
        this.timer = new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name(name + "-timer").factory());
        this.timer.setRemoveOnCancelPolicy(true);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        Objects.requireNonNull(command);
        Objects.requireNonNull(unit);
        return schedule0(new HuygensScheduledFuture<>(command, null, huygensContext(), this), delay, unit);
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
        Objects.requireNonNull(callable);
        Objects.requireNonNull(unit);
        return schedule0(new HuygensScheduledFuture<>(callable, huygensContext(), this), delay, unit);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, Trigger trigger) {
        Objects.requireNonNull(command);
        Objects.requireNonNull(trigger);
        return startTrigger(new HuygensTriggerFuture<>(command, huygensContext(), this, trigger));
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, Trigger trigger) {
        Objects.requireNonNull(callable);
        Objects.requireNonNull(trigger);
        return startTrigger(new HuygensTriggerFuture<>(callable, huygensContext(), this, trigger));
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
        Objects.requireNonNull(command);
        Objects.requireNonNull(unit);
        if (period <= 0) {
            throw new IllegalArgumentException("period must be greater than zero: " + period);
        }
        // A negative initial delay is treated as zero: no burst of catch-up runs.
        return startPeriodic(command, Math.max(0, unit.toNanos(initialDelay)), unit.toNanos(period), true);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
        Objects.requireNonNull(command);
        Objects.requireNonNull(unit);
        if (delay <= 0) {
            throw new IllegalArgumentException("delay must be greater than zero: " + delay);
        }
        // A negative initial delay is treated as zero: no burst of catch-up runs.
        return startPeriodic(command, Math.max(0, unit.toNanos(initialDelay)), unit.toNanos(delay), false);
    }

    /**
     * Starts a periodic task: the future is tracked before the submission is notified
     * so a cancellation from the listener untracks it at once, and the timer is armed
     * for the first run unless the task was cancelled during the notification.
     */
    private ScheduledFuture<?> startPeriodic(Runnable command, long initialDelayNanos, long periodNanos,
            boolean fixedRate) {
        checkRunning();
        HuygensPeriodicFuture schedule = new HuygensPeriodicFuture(command, huygensContext(), this, fixedRate, periodNanos);
        trackTask(schedule);
        schedule.taskSubmitted(this);
        if (schedule.isDone()) {
            // Cancelled during the submission notification: already untracked, not armed.
            return schedule;
        }
        try {
            schedule.start(initialDelayNanos);
        } catch (RuntimeException e) {
            // The timer is stopped: the executor was shut down while scheduling.
            untrackTask(schedule);
            schedule.cancel(false);
            throw e;
        }
        return schedule;
    }

    /**
     * Starts a trigger-based task: the future is tracked so the shutdown cancels it,
     * and the trigger computes the first run time. The submission is notified by the
     * future itself, exactly once before the first run.
     */
    private <V> ScheduledFuture<V> startTrigger(HuygensTriggerFuture<V> future) {
        checkRunning();
        trackTask(future);
        try {
            future.start();
        } catch (RuntimeException e) {
            // The timer is stopped: the executor was shut down while scheduling.
            untrackTask(future);
            future.cancel(false);
            throw e;
        }
        return future;
    }

    /** Arms a dispatch on the timer; the delay is in nanoseconds. */
    @SuppressWarnings("java:S1452") // The JDK schedule method returns ScheduledFuture<?>, the wildcard is imposed.
    ScheduledFuture<?> armTimer(Runnable dispatch, long delayNanos) {
        return timer.schedule(dispatch, delayNanos, TimeUnit.NANOSECONDS);
    }

    /**
     * Tracks the future before notifying the submission, so a cancellation from the
     * listener untracks it at once, and hands the dispatch to the timer unless the
     * task was cancelled during the notification. A zero or negative delay runs at
     * once, as the timer does.
     */
    private <V> ScheduledFuture<V> schedule0(HuygensScheduledFuture<V> future, long delay, TimeUnit unit) {
        checkRunning();
        trackTask(future);
        future.taskSubmitted(this);
        if (future.isDone()) {
            // Cancelled during the submission notification: already untracked, not armed.
            return future;
        }
        try {
            long number = future.nextArmingNumber();
            ScheduledFuture<?> timerFuture = timer.schedule(() -> dispatch(future), delay, unit);
            future.timerFuture(number, timerFuture);
            return future;
        } catch (RuntimeException e) {
            // The timer is stopped: the executor was shut down while scheduling.
            untrackTask(future);
            future.cancel(false);
            throw e;
        }
    }

    /**
     * Dispatched by the timer when the delay elapses: runs the task on one of the
     * executor's threads, without a permit of the bound.
     */
    private void dispatch(HuygensScheduledFuture<?> future) {
        if (future.isDone()) {
            // Cancelled while waiting in the timer.
            return;
        }
        try {
            executeUnbounded(future::run);
        } catch (RejectedExecutionException _) {
            // The executor was shut down while the timer fired: the shutdown already
            // cancelled the tracked futures.
            future.cancel(false);
        }
    }

    @Override
    public void shutdownByHuygens() {
        // Stop the timer first: no new dispatch once the executor is stopped.
        timer.shutdownNow();
        super.shutdownByHuygens();
    }
}
