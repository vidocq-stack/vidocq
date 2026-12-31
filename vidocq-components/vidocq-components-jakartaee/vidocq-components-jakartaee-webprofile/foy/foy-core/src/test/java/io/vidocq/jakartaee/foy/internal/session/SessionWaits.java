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
package io.vidocq.jakartaee.foy.internal.session;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * What the session tests wait for, instead of a fixed sleep: a time that the wall clock reaches (the
 * session code compares its stamps with {@link System#currentTimeMillis()}), a thread that is blocked, and a store that
 * another thread empties.
 */
final class SessionWaits {

    private static final long LIMIT_SECONDS = 10;

    private SessionWaits() {}

    /** Returns once the wall clock shows {@code millis} milliseconds more than when the call began. */
    static void clockAdvances(long millis) {
        long target = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < target) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    /** Returns once {@code store} holds no session: the thread that ends one removes it last. */
    static void isEmpty(InMemorySessionStore store) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (store.size() > 0) {
            if (System.nanoTime() > deadline) fail("the store still holds " + store.size() + " session(s)");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    /**
     * Returns once {@code thread} is blocked (waiting for a lock, a latch or a monitor) or has ended, so that
     * what the test asserts next is what a thread that did not wait would also have done.
     */
    static void isBlockedOrEnded(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (true) {
            switch (thread.getState()) {
                case BLOCKED, WAITING, TIMED_WAITING, TERMINATED -> {
                    return;
                }
                default -> {
                    if (System.nanoTime() > deadline) fail("the thread neither blocked nor ended: " + thread);
                    Thread.onSpinWait();
                }
            }
        }
    }
}
