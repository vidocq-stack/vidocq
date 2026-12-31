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
package io.vidocq.transport.chappe.http.internal;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * The token bucket of what an HTTP/2 or WebSocket peer may make the server do (BUG-20261204-03, BUG-20261210-146).
 */
class PeerBudgetTest {

    @Test
    void theBurstIsSpentThenRefused() {
        var budget = new PeerBudget(10, 0); // no refill: the test does not depend on the clock
        for (int i = 0; i < 10; i++) assertTrue(budget.take(), "token " + (i + 1));
        assertFalse(budget.take());
        assertFalse(budget.take(), "a refused take takes nothing, and stays refused");
    }

    @Test
    void tokensComeBackWithTimeUpToTheBurst() {
        var budget = new PeerBudget(2, 1_000_000_000); // a token per nanosecond
        assertTrue(budget.take());
        long since = System.nanoTime();
        while (System.nanoTime() - since < 1_000) Thread.onSpinWait();
        assertTrue(budget.take(), "refilled");
        assertTrue(budget.take(), "refilled");
    }
}
