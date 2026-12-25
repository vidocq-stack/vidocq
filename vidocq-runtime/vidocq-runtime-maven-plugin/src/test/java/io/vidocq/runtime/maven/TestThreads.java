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
package io.vidocq.runtime.maven;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

/** What a test needs from a thread it started, without a pause of a fixed length. */
public final class TestThreads {

    /** How long the wait parks between two looks at the thread's state. */
    private static final Duration POLL = Duration.ofMillis(1);

    private TestThreads() {}

    /**
     * Returns once {@code thread} is in {@code state}, or has ended: a thread that waits for a lock is
     * {@link Thread.State#BLOCKED}, one that sleeps {@link Thread.State#TIMED_WAITING}.
     *
     * <p>The wait has no deadline of its own: it lasts as long as the thread takes. What keeps a test from
     * waiting forever is the test's own {@code @Timeout}, which interrupts the thread that waits here; the wait
     * then stops, and leaves the interrupt set.
     *
     * @throws IllegalStateException when the waiting thread is interrupted before {@code thread} is in
     *         {@code state} or has ended
     */
    public static void awaitState(Thread thread, Thread.State state) {
        while (thread.getState() != state && thread.isAlive()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("interrupted while " + thread.getName() + " is "
                        + thread.getState() + ", not " + state);
            }
            LockSupport.parkNanos(POLL.toNanos());
        }
    }
}
