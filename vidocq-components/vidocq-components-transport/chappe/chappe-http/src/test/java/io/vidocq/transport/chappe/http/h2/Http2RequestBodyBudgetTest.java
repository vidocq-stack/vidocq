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
package io.vidocq.transport.chappe.http.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The request body bytes the streams of the process may hold unread, and the share of one client address. */
class Http2RequestBodyBudgetTest {

    private static final Object PEER = "203.0.113.0";
    private static final Object OTHER = "198.51.100.0";

    @Test
    void aChargeIsAllOrNothing() {
        var budget = new Http2RequestBodyBudget(1_000);

        assertTrue(budget.tryCharge(null, 600));
        assertFalse(budget.tryCharge(null, 401), "past what the process has left");
        assertEquals(600, budget.held());
        assertTrue(budget.tryCharge(null, 400));
        assertEquals(1_000, budget.held());
    }

    @Test
    void oneClientAddressHoldsAQuarterAtMost() {
        var budget = new Http2RequestBodyBudget(1_000);

        assertEquals(250, budget.peerLimit());
        assertTrue(budget.tryCharge(PEER, 250));
        assertFalse(budget.tryCharge(PEER, 1), "the share of the address is spent");
        assertTrue(budget.tryCharge(OTHER, 250), "another address has its own share");
        assertEquals(500, budget.held());
        assertEquals(250, budget.held(PEER));
    }

    @Test
    void theServerLimitBoundsTheAddressesTogether() {
        var budget = new Http2RequestBodyBudget(1_000);
        for (int i = 0; i < 4; i++) assertTrue(budget.tryCharge("peer" + i, 250));

        assertFalse(budget.tryCharge("another", 1), "the process has nothing left");
    }

    @Test
    void whatIsGivenBackIsChargedNoMore() {
        var budget = new Http2RequestBodyBudget(1_000);
        budget.tryCharge(PEER, 250);

        budget.give(PEER, 100);
        assertEquals(150, budget.held(PEER));
        assertTrue(budget.tryCharge(PEER, 100));
        budget.give(PEER, 250);
        assertEquals(0, budget.held());
        assertEquals(0, budget.held(PEER));
        budget.give(PEER, 10);
        assertEquals(0, budget.held(), "never negative");
    }

    @Test
    void nothingIsChargedForNoBytes() {
        var budget = new Http2RequestBodyBudget(0);

        assertTrue(budget.tryCharge(PEER, 0));
        assertFalse(budget.tryCharge(PEER, 1), "a budget of zero takes no byte");
        budget.give(PEER, 0);
        assertEquals(0, budget.held());
    }

    @Test
    void aNegativeLimitIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new Http2RequestBodyBudget(-1));
    }

    @Test
    void theLimitComesFromTheSystemPropertyValue() {
        assertEquals(Http2RequestBodyBudget.DEFAULT_LIMIT, Http2RequestBodyBudget.limitFrom(null));
        assertEquals(4_096, Http2RequestBodyBudget.limitFrom(" 4096 "));
        assertEquals(0, Http2RequestBodyBudget.limitFrom("0"));
        assertEquals(Http2RequestBodyBudget.DEFAULT_LIMIT, Http2RequestBodyBudget.limitFrom("-1"));
        assertEquals(Http2RequestBodyBudget.DEFAULT_LIMIT, Http2RequestBodyBudget.limitFrom("lots"));
        assertEquals(268_435_456L, Http2RequestBodyBudget.DEFAULT_LIMIT);
        assertEquals(
                Http2RequestBodyBudget.DEFAULT_LIMIT,
                Http2RequestBodyBudget.shared().limit());
    }
}
