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
package io.vidocq.runtime.it.chaos;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Where a request stops until its test lets it go. The test arms a gate, sends the requests, waits until they have
 * all arrived, does what it has to and opens the gate. The waits end after a minute: a hang fails the test instead of
 * blocking the build, and is no bound on what is tested.
 */
public final class Gate {

    private static final long HANG_GUARD_SECONDS = 60;

    private static volatile Gate current = new Gate();

    private final Semaphore arrivals = new Semaphore(0);
    private final CountDownLatch opened = new CountDownLatch(1);

    /** A new gate, closed: the one the next requests stop at. */
    public static Gate arm() {
        current = new Gate();
        return current;
    }

    static Gate current() {
        return current;
    }

    /** Called by a request: counts its arrival, then waits for the gate to open. */
    void pass() {
        arrivals.release();
        try {
            if (!opened.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The gate was never opened");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted at the gate", e);
        }
    }

    /** Waits until {@code requests} more requests stand at the gate. */
    public void awaitArrivals(int requests) throws InterruptedException {
        if (!arrivals.tryAcquire(requests, HANG_GUARD_SECONDS, TimeUnit.SECONDS)) {
            throw new AssertionError("Only " + arrivals.availablePermits() + " of " + requests + " requests arrived");
        }
    }

    /**
     * Whether a request arrives within {@code millis}: for a request that must not arrive, which no event can show.
     * A server that wrongly handles it may be too slow to be caught; one that rightly holds it back never fails.
     */
    public boolean arrivesWithin(long millis) throws InterruptedException {
        return arrivals.tryAcquire(millis, TimeUnit.MILLISECONDS);
    }

    /** The requests that arrived and that no {@link #awaitArrivals} has counted yet. */
    public int uncounted() {
        return arrivals.availablePermits();
    }

    /** Lets every request through, those still to come too. */
    public void open() {
        opened.countDown();
    }
}
