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

import io.vidocq.huygens.core.Huygens;
import io.vidocq.huygens.core.MaxAsyncExempt;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The tuning attributes of a definition ({@link Huygens.Tuning}) applied around each task
 * run: a semaphore bounding the number of concurrently running tasks ({@code maxAsync},
 * acquired on the execution thread so extra tasks wait on their own virtual thread), and
 * a watchdog reporting a task still running after {@code hungTaskThresholdMillis}.
 */
final class ExecutorTuning {

    private static final System.Logger LOG = System.getLogger(ExecutorTuning.class.getName());

    private final Semaphore permits;
    private final long hungTaskThresholdMillis;
    private final Consumer<String> hungTaskHook;
    private volatile ScheduledExecutorService watchdog;

    ExecutorTuning(Huygens.Tuning tuning) {
        this(tuning, identity -> LOG.log(System.Logger.Level.WARNING, "hung task still running: " + identity));
    }

    ExecutorTuning(Huygens.Tuning tuning, Consumer<String> hungTaskHook) {
        this.permits = tuning.maxAsync() > 0 ? new Semaphore(tuning.maxAsync()) : null;
        this.hungTaskThresholdMillis = tuning.hungTaskThresholdMillis();
        this.hungTaskHook = hungTaskHook;
    }

    Runnable tuned(Runnable task, String identity) {
        if (permits == null && hungTaskThresholdMillis < 0) {
            return task;
        }
        boolean exempt = isMaxAsyncExempt(task);
        return () -> {
            Hold hold = acquire(identity, exempt);
            try {
                task.run();
            } finally {
                hold.release();
            }
        };
    }

    <V> Callable<V> tuned(Callable<V> task, String identity) {
        if (permits == null && hungTaskThresholdMillis < 0) {
            return task;
        }
        return () -> {
            Hold hold = acquire(identity, false);
            try {
                return task.call();
            } finally {
                hold.release();
            }
        };
    }

    void close() {
        if (watchdog != null) {
            watchdog.shutdownNow();
        }
    }

    // Spec javadoc of maxAsync: the bound "does not apply to tasks that are scheduled
    // via Asynchronous#runAt()" — marked by the adapter with MaxAsyncExempt, directly or
    // carried by the scheduled future that wraps the marked task.
    private static boolean isMaxAsyncExempt(Runnable task) {
        return task instanceof MaxAsyncExempt
                || task instanceof HuygensScheduledFuture<?> future && future.maxAsyncExempt();
    }

    private Hold acquire(String identity, boolean maxAsyncExempt) {
        boolean permit = false;
        if (permits != null && !maxAsyncExempt) {
            try {
                permits.acquire();
                permit = true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("interrupted while waiting for a maxAsync permit");
            }
        }
        AtomicBoolean done = new AtomicBoolean();
        ScheduledFuture<?> watchdogFuture = null;
        if (hungTaskThresholdMillis >= 0) {
            watchdogFuture = watchdog().schedule(() -> {
                if (!done.get()) {
                    hungTaskHook.accept(identity);
                }
            }, hungTaskThresholdMillis, TimeUnit.MILLISECONDS);
        }
        return new Hold(permit, done, watchdogFuture);
    }

    private ScheduledExecutorService watchdog() {
        if (watchdog == null) {
            synchronized (this) {
                if (watchdog == null) {
                    watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread thread = new Thread(r, "huygens-hung-task-watchdog");
                        thread.setDaemon(true);
                        return thread;
                    });
                }
            }
        }
        return watchdog;
    }

    /** A held permit and watchdog, released when the task run ends. */
    private final class Hold {
        private final boolean permit;
        private final AtomicBoolean done;
        private final ScheduledFuture<?> watchdogFuture;

        Hold(boolean permit, AtomicBoolean done, ScheduledFuture<?> watchdogFuture) {
            this.permit = permit;
            this.done = done;
            this.watchdogFuture = watchdogFuture;
        }

        void release() {
            done.set(true);
            if (watchdogFuture != null) {
                watchdogFuture.cancel(false);
            }
            if (permit) {
                permits.release();
            }
        }
    }
}
