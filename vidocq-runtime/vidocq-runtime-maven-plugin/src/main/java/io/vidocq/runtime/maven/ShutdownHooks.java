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

import java.util.concurrent.locks.LockSupport;

/**
 * The shutdown hook of a goal that runs until Ctrl+C: {@code vidocq:dev}, {@code vidocq:run}, {@code vidocq:test}.
 *
 * <p>On Ctrl+C the JVM runs its shutdown hooks, the goal's and Maven's, which uninstalls Maven's console. A goal that
 * returned then let Maven go on as if the build ended: it printed BUILD SUCCESS, uninstalled its console a second time,
 * and its launcher printed {@code IllegalStateException: Already uninstalled} with the dump of its class loaders
 * (BUG-20270101-57). The goal waits instead for the JVM to end, which it does once the hooks did.</p>
 */
public final class ShutdownHooks {

    private ShutdownHooks() {}

    /**
     * Removes {@code hook}, once the goal ends by itself; when the JVM is running it already (Ctrl+C), waits for the
     * JVM to end, and never returns.
     */
    public static void removeOrAwaitExit(Thread hook) {
        removeOrAwaitExit(() -> Runtime.getRuntime().removeShutdownHook(hook), ShutdownHooks::awaitExit);
    }

    // package-private for the unit test.
    static void removeOrAwaitExit(Runnable remove, Runnable awaitExit) {
        try {
            remove.run();
        } catch (IllegalStateException _) {
            // The JVM is shutting down: returning would let Maven go on.
            awaitExit.run();
        }
    }

    /**
     * Parks the calling thread until the JVM halts, after its hooks. The interrupt the goal's hook sent to end the
     * session is cleared; a later one ends the wait.
     */
    // package-private for the unit test.
    static void awaitExit() {
        // Clears the interrupt of the goal's hook, if it sent one: the signal that ended the session, not the JVM.
        Thread.interrupted();
        while (!Thread.currentThread().isInterrupted()) {
            LockSupport.park(ShutdownHooks.class);
        }
    }
}
