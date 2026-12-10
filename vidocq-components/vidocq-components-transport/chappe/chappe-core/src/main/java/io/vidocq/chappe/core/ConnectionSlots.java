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
package io.vidocq.chappe.core;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import io.vidocq.chappe.api.ServerConfig;

/**
 * The connections a server handles at once, against {@code maxConnections} (BUG-20261210-81). The accept loop, the
 * only thread that takes a slot, waits for a free one before it calls {@code accept()}, and takes it once a connection
 * came; the connection gives it back once, when it is closed, or the loop does when it does not hand the connection
 * over (a failed setup, a refused dispatch). The count is the connections accepted and not yet closed, exactly.
 */
final class ConnectionSlots {

    private final int max;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition freed = lock.newCondition();
    private int taken; // guarded by lock

    /** @param max the most slots taken at once; {@link ServerConfig#UNLIMITED_CONNECTIONS} for no limit */
    ConnectionSlots(int max) {
        this.max = max;
    }

    /** The limit; {@link ServerConfig#UNLIMITED_CONNECTIONS} when there is none. */
    int max() {
        return max;
    }

    /** Whether a slot is free now. */
    boolean free() {
        lock.lock();
        try {
            return !atLimit();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits for a slot to be free. With a single thread taking slots, the slot is still free when it takes it: the
     * others only give slots back.
     */
    void awaitFree() throws InterruptedException {
        lock.lock();
        try {
            while (atLimit()) {
                freed.await();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Takes a slot for a connection accepted, whether or not one is free. */
    void take() {
        lock.lock();
        try {
            taken++;
        } finally {
            lock.unlock();
        }
    }

    /** Gives back a slot taken. */
    void giveBack() {
        lock.lock();
        try {
            if (taken > 0) taken--;
            freed.signal();
        } finally {
            lock.unlock();
        }
    }

    /** The slots taken now: the connections accepted and not yet closed. */
    int taken() {
        lock.lock();
        try {
            return taken;
        } finally {
            lock.unlock();
        }
    }

    /** Whether a thread waits for a free slot now. */
    boolean awaited() {
        lock.lock();
        try {
            return lock.hasWaiters(freed);
        } finally {
            lock.unlock();
        }
    }

    private boolean atLimit() {
        return max != ServerConfig.UNLIMITED_CONNECTIONS && taken >= max;
    }
}
