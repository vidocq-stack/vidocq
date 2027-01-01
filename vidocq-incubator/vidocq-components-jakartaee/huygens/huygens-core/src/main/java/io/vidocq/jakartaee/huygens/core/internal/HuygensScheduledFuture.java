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
    // The future of the timer holding the dispatch, for the delay. Set by the
    // scheduling thread, read by the applying threads.
    private volatile ScheduledFuture<?> timerFuture;

    public HuygensScheduledFuture(Runnable runnable, V result, HuygensContextService context,
            HuygensScheduledExecutor owner) {
        super(runnable, result, context);
        this.owner = owner;
    }

    public HuygensScheduledFuture(Callable<V> callable, HuygensContextService context, HuygensScheduledExecutor owner) {
        super(callable, context);
        this.owner = owner;
    }

    /** The future of the timer, set by the executor when the dispatch is scheduled. */
    void timerFuture(ScheduledFuture<?> timerFuture) {
        this.timerFuture = timerFuture;
        if (isDone()) {
            // Cancelled between the arming and the setting of the timer future: cancel
            // the timer entry at once so it does not stay queued until it fires.
            timerFuture.cancel(false);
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
        ScheduledFuture<?> timer = timerFuture;
        if (timer != null) {
            // Also cancel the dispatch in the timer: with the remove-on-cancel policy
            // of the timer, a cancelled task is never dispatched.
            timer.cancel(mayInterruptIfRunning);
        }
        return super.cancel(mayInterruptIfRunning);
    }

    @Override
    public long getDelay(TimeUnit unit) {
        ScheduledFuture<?> timer = timerFuture;
        return timer != null ? timer.getDelay(unit) : 0;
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
