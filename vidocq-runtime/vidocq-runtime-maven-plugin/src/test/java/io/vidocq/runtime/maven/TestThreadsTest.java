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

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestThreadsTest {

    @Test
    void returnsOnceTheThreadIsInTheState() throws InterruptedException {
        Object lock = new Object();
        AtomicBoolean entered = new AtomicBoolean();
        Thread blocked;
        synchronized (lock) {
            blocked = Thread.ofPlatform().daemon().start(() -> {
                synchronized (lock) {
                    entered.set(true);
                }
            });
            TestThreads.awaitState(blocked, Thread.State.BLOCKED);
            assertEquals(Thread.State.BLOCKED, blocked.getState(), "it waits for the lock the test holds");
            assertFalse(entered.get());
        }
        blocked.join();
        assertTrue(entered.get());
    }

    @Test
    void returnsOnceTheThreadHasEnded() throws InterruptedException {
        Thread ended = Thread.ofPlatform().start(() -> { });
        ended.join();
        assertDoesNotThrow(() -> TestThreads.awaitState(ended, Thread.State.BLOCKED));
        assertEquals(Thread.State.TERMINATED, ended.getState());
    }

    /**
     * The wait has no deadline of its own: a test's {@code @Timeout} interrupts it, and the wait must stop
     * then, or the test thread would keep polling after the timeout.
     */
    @Test
    void anInterruptStopsTheWaitAndStaysSet() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        Thread parked = Thread.ofPlatform().daemon().start(() -> {
            while (release.getCount() > 0) {
                LockSupport.park(); // WAITING, never BLOCKED
            }
        });
        IllegalStateException stopped;
        boolean stillInterrupted;
        try {
            Thread.currentThread().interrupt();
            stopped = assertThrows(IllegalStateException.class,
                    () -> TestThreads.awaitState(parked, Thread.State.BLOCKED));
        } finally {
            stillInterrupted = Thread.interrupted();
            release.countDown();
            LockSupport.unpark(parked);
            parked.join();
        }
        assertTrue(stopped.getMessage().contains("interrupted"), stopped.getMessage());
        assertTrue(stillInterrupted, "the interrupt is still set");
    }
}
