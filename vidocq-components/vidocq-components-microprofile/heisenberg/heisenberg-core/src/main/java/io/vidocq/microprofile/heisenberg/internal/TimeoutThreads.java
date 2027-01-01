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
package io.vidocq.microprofile.heisenberg.internal;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The platform threads of {@code @Timeout}, and the only ones Heisenberg creates: a documented exception to "virtual
 * threads everywhere" (BUG-20270101-53).
 *
 * <p>A virtual thread that burns CPU is never preempted and keeps its carrier, whatever interrupts it. With as many
 * such methods as carriers, no other virtual thread runs: no deadline is noticed, and neither the
 * {@code TimeoutException}, nor the retries, the fallback and the completion of the caller's future happen before one
 * of the methods ends. Two things therefore stay off the carriers:</p>
 * <ul>
 *   <li>an asynchronous invocation runs on a platform thread, which the operating system preempts. It is a new daemon
 *       thread, as it was a new virtual thread before: it inherits the same context and ends with the invocation, so
 *       there is no pool to shut down and no thread local survives a call. At most
 *       {@value #MAX_PLATFORM_INVOCATIONS} run at once; beyond that an invocation runs on a virtual thread, and the
 *       guarantee above no longer covers it.</li>
 *   <li>the deadline of a synchronous invocation is kept by one platform thread, {@code heisenberg-timeout-timer},
 *       shared by all of them. It is a daemon, is created at the first synchronous {@code @Timeout} invocation and
 *       ends after {@value #TIMER_IDLE_SECONDS} seconds with none to watch, so that a container that shuts down leaves
 *       no thread behind.</li>
 * </ul>
 * <p>What this does not cover: virtual threads that burn CPU outside an asynchronous {@code @Timeout} invocation keep
 * their carriers, and an asynchronous call waits for one of them as any virtual thread does.</p>
 */
final class TimeoutThreads {

    static final int MAX_PLATFORM_INVOCATIONS = 256;
    /** One permit for each asynchronous invocation that may run on a platform thread. */
    static final Semaphore PLATFORM_INVOCATIONS = new Semaphore(MAX_PLATFORM_INVOCATIONS);

    private static final String NAME = "heisenberg-timeout";
    private static final int TIMER_IDLE_SECONDS = 10;
    private static final ScheduledThreadPoolExecutor TIMER = timer();

    private TimeoutThreads() {}

    /** Starts {@code invocation} on a platform thread while a permit is left, on a virtual thread otherwise. */
    static Thread startInvocation(Runnable invocation) {
        if (!PLATFORM_INVOCATIONS.tryAcquire()) {
            return Thread.ofVirtual().name(NAME).start(invocation);
        }
        boolean started = false;
        try {
            Thread thread = Thread.ofPlatform().name(NAME).daemon().start(() -> {
                try {
                    invocation.run();
                } finally {
                    PLATFORM_INVOCATIONS.release();
                }
            });
            started = true;
            return thread;
        } finally {
            if (!started) {
                PLATFORM_INVOCATIONS.release();
            }
        }
    }

    /** Runs {@code deadline}, which must not block, on the timer thread in {@code nanos} nanoseconds. */
    static ScheduledFuture<Void> schedule(Runnable deadline, long nanos) {
        return TIMER.schedule(() -> {
            deadline.run();
            return null;
        }, nanos, TimeUnit.NANOSECONDS);
    }

    private static ScheduledThreadPoolExecutor timer() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = Thread.ofPlatform().name(NAME + "-timer").daemon()
                    .inheritInheritableThreadLocals(false).unstarted(task);
            // The thread that happens to create it belongs to an application: do not keep that one's loader.
            thread.setContextClassLoader(TimeoutThreads.class.getClassLoader());
            return thread;
        });
        timer.setKeepAliveTime(TIMER_IDLE_SECONDS, TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }
}
