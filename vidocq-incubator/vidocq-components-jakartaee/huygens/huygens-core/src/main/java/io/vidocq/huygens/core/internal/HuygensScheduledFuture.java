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

import io.vidocq.huygens.core.MaxAsyncExempt;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import jakarta.enterprise.concurrent.SkippedException;
import jakarta.enterprise.concurrent.Trigger;
import java.util.Date;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * H3 (PLAN.md): a scheduled task — both the {@link ScheduledFuture} the caller holds and
 * the {@link Runnable} the scheduler submits to the managed executor. The thread context
 * is captured once, at {@code schedule()} time, and applied around every run; the
 * {@link ContextualTask} marker keeps the executor from capturing again. Repeating tasks
 * re-enqueue themselves after each run (fixed rate, fixed delay, or {@link Trigger}).
 */
final class HuygensScheduledFuture<V> implements ScheduledFuture<V>, Runnable, ContextualTask, Delayed {

    private final HuygensManagedScheduledExecutorService owner;
    private final Object task;
    private final Runnable runnable;
    private final Callable<V> callable;
    private final ContextCapture.CapturedContext captured;
    private final ManagedTaskListener listener;
    private final String identityName;
    private final Trigger trigger;
    private final long periodMillis;
    private final boolean fixedRate;
    private final boolean repeating;
    private final boolean maxAsyncExempt;
    private final Date taskScheduledTime;

    private volatile long nextRunMillis;
    /** Single writer per instance (its own run(), after the queue handoff); volatile publishes to getDelay readers. */
    private volatile long scheduledStartMillis;
    private volatile boolean cancelled;
    private volatile boolean done;
    /** Set on the first skipped run: once skipped, get() throws it, even while the task is rescheduled. */
    private final AtomicReference<SkippedException> skipped = new AtomicReference<>();
    private V result;
    private Throwable failure;
    private final CountDownLatch completion = new CountDownLatch(1);
    private HuygensLastExecution lastExecution;

    /** The scheduling parameters of a task, grouped to keep the constructor readable. */
    record ScheduleSpec(Trigger trigger, long periodMillis, boolean fixedRate, Date taskScheduledTime) {
    }

    HuygensScheduledFuture(HuygensManagedScheduledExecutorService owner, Runnable runnable, Callable<V> callable,
            ContextCapture.CapturedContext captured, ManagedTaskListener listener, String identityName,
            ScheduleSpec spec) {
        this.owner = owner;
        this.task = callable != null ? callable : runnable;
        this.runnable = runnable;
        this.callable = callable;
        this.captured = captured;
        this.listener = listener;
        this.identityName = identityName;
        this.trigger = spec.trigger();
        this.periodMillis = spec.periodMillis();
        this.fixedRate = spec.fixedRate();
        this.repeating = spec.trigger() != null || spec.periodMillis() > 0;
        this.maxAsyncExempt = runnable instanceof MaxAsyncExempt;
        this.taskScheduledTime = spec.taskScheduledTime();
    }

    boolean isRepeating() {
        return repeating;
    }

    // The name a hung-task report names: the IDENTITY_NAME property, else the task class.
    String identity() {
        return identityName != null ? identityName : task.getClass().getName();
    }

    /** Whether the wrapped task is exempt from the maxAsync bound (scheduled via Asynchronous#runAt). */
    boolean maxAsyncExempt() {
        return maxAsyncExempt;
    }

    /**
     * Whether this run must be skipped — consulted before every run, the first included
     * (the spec javadoc of {@link Trigger#skipRun} passes a null lastExecution when the
     * task has not yet run). An unchecked exception from the trigger skips the run and
     * becomes the cause of the {@link SkippedException} the future throws.
     */
    private boolean isSkipped() {
        if (trigger == null) {
            return false;
        }
        try {
            return trigger.skipRun(lastExecution, new Date(nextRunMillis));
        } catch (RuntimeException e) {
            markSkipped(e);
            return true;
        }
    }

    /**
     * Records the skipped state (the first skip wins) and unblocks a get() waiting on the
     * completion: once skipped, the future's result throws {@link SkippedException} even
     * while the task goes on being rescheduled.
     */
    private void markSkipped(Throwable cause) {
        var exception = cause == null ? new SkippedException() : new SkippedException(cause);
        if (skipped.compareAndSet(null, exception)) {
            completion.countDown();
        }
    }

    /**
     * Computes the first run time and enqueues the task. */
    void scheduleFirst(long initialDelayMillis) {
        if (trigger != null) {
            Date first = trigger.getNextRunTime(null, taskScheduledTime);
            if (first == null) {
                done = true;
                completion.countDown();
                return;
            }
            scheduledStartMillis = first.getTime();
        } else {
            scheduledStartMillis = System.currentTimeMillis() + initialDelayMillis;
        }
        nextRunMillis = scheduledStartMillis;
        owner.enqueue(this);
    }

    @Override
    @SuppressWarnings("java:S1181") // Throwable is deliberate: an Error from the task is recorded as its failure, not left to kill the executor thread
    public void run() {
        if (cancelled || done) {
            return;
        }
        if (isSkipped()) {
            // spec javadoc of Trigger.skipRun: the run is skipped and rescheduled, and
            // once skipped the future's result throws SkippedException
            markSkipped(null);
            scheduleNextTriggerRun();
            return;
        }
        long runStartMillis = System.currentTimeMillis();
        if (listener != null) {
            listener.taskStarting(this, owner, task);
        }
        var restorer = captured.begin();
        try {
            if (callable != null) {
                result = callable.call();
            } else {
                runnable.run();
            }
        } catch (Throwable t) {
            failure = t;
        } finally {
            restorer.endContext();
        }
        long runEndMillis = System.currentTimeMillis();
        if (failure != null) {
            // One-shot: completes exceptionally. Repeating: subsequent runs are suppressed.
            // taskDone carries the failure (spec javadoc of ManagedTaskListener); a
            // cancellation already notified through cancel() is not notified again.
            if (!cancelled && listener != null) {
                listener.taskDone(this, owner, task, failure);
            }
            done = true;
            completion.countDown();
            return;
        }
        if (!cancelled && listener != null) {
            listener.taskDone(this, owner, task, null);
        }
        if (!repeating) {
            done = true;
            completion.countDown();
            return;
        }
        lastExecution = new HuygensLastExecution(identityName, result, scheduledStartMillis,
                runStartMillis, runEndMillis);
        scheduleNext();
    }

    /**
     * The read-modify-write of {@link #scheduledStartMillis} runs on the single writer thread
     * (this task's own run); the queue handoff and the volatile field publish it to the other threads.
     */
    @SuppressWarnings("java:S3078")
    private void scheduleNext() {
        if (cancelled || done || !owner.isAccepting()) {
            done = true;
            completion.countDown();
            return;
        }
        if (trigger != null) {
            scheduleNextTriggerRun();
            return;
        }
        scheduledStartMillis = fixedRate
                ? scheduledStartMillis + periodMillis
                : System.currentTimeMillis() + periodMillis;
        nextRunMillis = scheduledStartMillis;
        resubmit();
    }

    private void scheduleNextTriggerRun() {
        if (cancelled || done || !owner.isAccepting()) {
            done = true;
            completion.countDown();
            return;
        }
        Date next = trigger.getNextRunTime(lastExecution, taskScheduledTime);
        if (next == null) {
            done = true;
            completion.countDown();
            return;
        }
        scheduledStartMillis = next.getTime();
        nextRunMillis = scheduledStartMillis;
        resubmit();
    }

    /**
     * Re-enqueues the task for its next run and notifies {@code taskSubmitted} again — the
     * task lifecycle table of the {@link ManagedTaskListener} javadoc runs every run through
     * the sequences 1A–3A then 1B–3B: after "Reschedule", {@code taskSubmitted} fires before
     * the next {@code taskStarting}. The notification precedes the enqueue, so it always
     * precedes the next run's {@code taskStarting}.
     */
    private void resubmit() {
        if (listener != null) {
            listener.taskSubmitted(this, owner, task);
        }
        owner.enqueue(this);
    }

    // --- Delayed --------------------------------------------------------------------

    @Override
    public long getDelay(TimeUnit unit) {
        return unit.convert(nextRunMillis - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
        return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
    }

    // --- Future ---------------------------------------------------------------------

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        if (done || cancelled) {
            return false;
        }
        cancelled = true;
        owner.remove(this);
        if (listener != null) {
            // taskAborted on the cancellation, then taskDone — the spec javadoc's state
            // diagram ends every cancelled task with taskDone.
            var cancellation = new CancellationException("cancelled");
            listener.taskAborted(this, owner, task, cancellation);
            listener.taskDone(this, owner, task, cancellation);
        }
        completion.countDown();
        return true;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public boolean isDone() {
        return done || cancelled;
    }

    @Override
    public V get() throws InterruptedException, ExecutionException {
        if (skipped.get() != null) {
            throw skipped.get();
        }
        completion.await();
        return outcome();
    }

    @Override
    public V get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (skipped.get() != null) {
            throw skipped.get();
        }
        if (!completion.await(timeout, unit)) {
            throw new TimeoutException();
        }
        return outcome();
    }

    private V outcome() throws ExecutionException {
        if (skipped.get() != null) {
            // once a run is skipped, the future's result throws SkippedException (spec
            // javadoc of Trigger.skipRun), even if the task later runs or completes
            throw skipped.get();
        }
        if (cancelled) {
            throw new CancellationException();
        }
        if (failure != null) {
            throw new ExecutionException(failure);
        }
        return result;
    }
}
