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

import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The {@link ScheduledFuture} of a task scheduled on the managed scheduled executor
 * service of Huygens: a {@link HuygensFutureTask} that the timer of
 * {@link HuygensScheduledExecutor} dispatches when its delay elapses. The delay is read
 * from the future the timer holds for the dispatch; cancelling this future cancels the
 * timer's too, so a cancelled task is never dispatched. The task itself keeps the
 * context of the scheduling thread, applied by {@link HuygensFutureTask#run()} when the
 * executor runs it.
 * <p>
 * Non-sealed: the recurring tasks of Huygens extend it
 * ({@link HuygensRecurringFuture}).
 */
public sealed class HuygensScheduledFuture<V> extends HuygensFutureTask<V> implements ScheduledFuture<V>
        permits HuygensRecurringFuture {

    private final HuygensScheduledExecutor owner;
    // The number of the last arming of the timer, taken before the timer is asked
    // to schedule the dispatch.
    private final AtomicLong armingCounter = new AtomicLong();
    // The timer future of the highest-numbered arming, for the delay and the
    // cancellation: a stale future must not overwrite a newer one.
    private final AtomicReference<TimerFuture> timerFuture = new AtomicReference<>();

    /** The timer future of one arming, with the number of the arming. */
    private record TimerFuture(long number, ScheduledFuture<?> future) {
    }

    public HuygensScheduledFuture(Runnable runnable, V result, HuygensContextService context,
            HuygensScheduledExecutor owner) {
        super(runnable, result, context);
        this.owner = owner;
    }

    public HuygensScheduledFuture(Callable<V> callable, HuygensContextService context, HuygensScheduledExecutor owner) {
        super(callable, context);
        this.owner = owner;
    }

    /** The number of the next arming, taken before the timer is asked to schedule it. */
    final long nextArmingNumber() {
        return armingCounter.incrementAndGet();
    }

    /**
     * Stores the timer future of an arming. With a delay near zero the timer fires
     * the dispatch and the run re-arms before the arming thread stores its future:
     * the pair (number, future) is stored keeping the highest number, so a stale
     * future never overwrites a newer one.
     */
    void timerFuture(long number, ScheduledFuture<?> future) {
        TimerFuture update = new TimerFuture(number, future);
        TimerFuture stored = timerFuture.accumulateAndGet(update, (current, u) ->
                current == null || u.number() > current.number() ? u : current);
        if (stored == update && isDone()) {
            // Cancelled between the arming and the storing of its timer future: cancel
            // the timer entry at once so it does not stay queued until it fires.
            future.cancel(false);
        }
    }

    /** The executor that owns this future. */
    final HuygensScheduledExecutor owner() {
        return owner;
    }

    @Override
    protected void done() {
        // The executor stops tracking this future, on whatever thread completes it.
        owner.untrackTask(this);
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        TimerFuture timer = timerFuture.get();
        if (timer != null) {
            // Also cancel the dispatch in the timer: with the remove-on-cancel policy
            // of the timer, a cancelled task is never dispatched.
            timer.future().cancel(mayInterruptIfRunning);
        }
        return super.cancel(mayInterruptIfRunning);
    }

    @Override
    public long getDelay(TimeUnit unit) {
        TimerFuture timer = timerFuture.get();
        return timer != null ? timer.future().getDelay(unit) : 0;
    }

    @Override
    public int compareTo(Delayed other) {
        if (other == this) {
            return 0;
        }
        long delay = getDelay(TimeUnit.NANOSECONDS);
        return Long.compare(delay, other.getDelay(TimeUnit.NANOSECONDS));
    }
}
