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

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20270101-57: after Ctrl+C, {@code vidocq:dev} returned while the JVM was shutting down, Maven went on, printed
 * BUILD SUCCESS and uninstalled its console a second time ({@code IllegalStateException: Already uninstalled}, with
 * the class loader dump of the launcher). A goal whose hook the JVM is running now waits for the JVM to end.
 */
class ShutdownHooksTest {

    @Test
    void aHookThatCanBeRemovedLetsTheGoalReturn() {
        AtomicBoolean waited = new AtomicBoolean();

        ShutdownHooks.removeOrAwaitExit(() -> { }, () -> waited.set(true));

        assertFalse(waited.get());
    }

    @Test
    void aHookTheJvmIsRunningKeepsTheGoalFromReturning() {
        AtomicBoolean waited = new AtomicBoolean();

        ShutdownHooks.removeOrAwaitExit(() -> {
            throw new IllegalStateException("Shutdown in progress");
        }, () -> waited.set(true));

        assertTrue(waited.get());
    }

    /**
     * The wait ignores the interrupt the hook sent to end the session, and lasts until the JVM halts; only a later
     * interrupt ends it.
     */
    @Test
    void theWaitOutlastsTheInterruptOfTheHook() throws InterruptedException {
        AtomicBoolean returned = new AtomicBoolean();
        Thread goal = Thread.ofVirtual().unstarted(() -> {
            Thread.currentThread().interrupt(); // what the hook of vidocq:dev does to the Maven thread
            ShutdownHooks.awaitExit();
            returned.set(true);
        });
        goal.start();
        while (goal.isAlive() && goal.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }

        assertTrue(goal.isAlive());
        assertFalse(returned.get());

        goal.interrupt();
        goal.join();
        assertTrue(returned.get());
    }
}
