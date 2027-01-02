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
package io.vidocq.jakartaee.cassini.internal;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bytes of the request entities the server holds at once, and the share of a client address: what fits is
 * reserved, what does not is refused as the server's or the address's, and what is given back can be reserved again.
 */
class RequestEntityBudgetTest {

    private static final Object ALICE = new Object();
    private static final Object BOB = new Object();

    @Test
    void aShareIsAQuarterOfTheBudget() {
        RequestEntityBudget budget = new RequestEntityBudget(1_000);

        assertEquals(1_000, budget.limit());
        assertEquals(250, budget.peerLimit());
        assertTrue(budget.enabled());
    }

    @Test
    void aBudgetOfZeroCountsNothing() {
        assertFalse(new RequestEntityBudget(0).enabled());
    }

    @Test
    void aNegativeBudgetIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new RequestEntityBudget(-1));
    }

    @Test
    void whatFitsIsReservedAndCounted() {
        RequestEntityBudget budget = new RequestEntityBudget(1_000);

        assertEquals(RequestEntityBudget.Grant.GRANTED, budget.reserve(ALICE, 250));

        assertEquals(250, budget.held());
        assertEquals(250, budget.held(ALICE));
        assertEquals(0, budget.held(BOB));
    }

    @Test
    void anAddressThatHoldsItsShareIsRefusedAsItself() {
        RequestEntityBudget budget = new RequestEntityBudget(1_000);
        budget.reserve(ALICE, 200);

        assertEquals(RequestEntityBudget.Grant.PEER_FULL, budget.reserve(ALICE, 51));
        assertEquals(RequestEntityBudget.Grant.GRANTED, budget.reserve(BOB, 250), "the others keep their room");
        assertEquals(450, budget.held());
    }

    @Test
    void aServerThatHoldsItsBudgetRefusesEveryAddress() {
        RequestEntityBudget budget = new RequestEntityBudget(1_000);
        for (int i = 0; i < 4; i++) budget.reserve(new Object(), 250);

        assertEquals(RequestEntityBudget.Grant.SERVER_FULL, budget.reserve(BOB, 1));
        assertEquals(RequestEntityBudget.Grant.SERVER_FULL, budget.reserve(null, 1));
    }

    @Test
    void anUnknownAddressIsBoundedByTheServerOnly() {
        RequestEntityBudget budget = new RequestEntityBudget(1_000);

        assertEquals(RequestEntityBudget.Grant.GRANTED, budget.reserve(null, 900));
        assertEquals(RequestEntityBudget.Grant.SERVER_FULL, budget.reserve(null, 101));
    }

    @Test
    void aRefusedReservationReservesNothing() {
        RequestEntityBudget budget = new RequestEntityBudget(1_000);
        budget.reserve(ALICE, 200);

        budget.reserve(ALICE, 100);

        assertEquals(200, budget.held());
        assertEquals(200, budget.held(ALICE));
    }

    @Test
    void whatIsGivenBackCanBeReservedAgain() {
        RequestEntityBudget budget = new RequestEntityBudget(1_000);
        budget.reserve(ALICE, 250);

        budget.give(ALICE, 100);
        assertEquals(150, budget.held(ALICE));
        assertEquals(RequestEntityBudget.Grant.GRANTED, budget.reserve(ALICE, 100));
        budget.give(ALICE, 250);

        assertEquals(0, budget.held());
        assertEquals(0, budget.held(ALICE));
        budget.give(ALICE, 0);
        assertEquals(0, budget.held());
    }

    @Test
    void theLimitComesFromTheSystemPropertyAndFallsBackToTheDefault() {
        assertEquals(RequestEntityBudget.DEFAULT_LIMIT, RequestEntityBudget.limitFrom(null));
        assertEquals(1_000, RequestEntityBudget.limitFrom(" 1000 "));
        assertEquals(0, RequestEntityBudget.limitFrom("0"));
        assertEquals(RequestEntityBudget.DEFAULT_LIMIT, RequestEntityBudget.limitFrom("lots"));
        assertEquals(RequestEntityBudget.DEFAULT_LIMIT, RequestEntityBudget.limitFrom("-5"));
    }

    @Test
    void theBudgetOfTheProcessIsMadeOnceAndCanBeReplaced() {
        RequestEntityBudget mine = new RequestEntityBudget(10);
        RequestEntityBudget previous = RequestEntityBudget.replaceShared(mine);
        try {
            assertEquals(mine, RequestEntityBudget.shared());
            RequestEntityBudget.replaceShared(null);
            RequestEntityBudget first = RequestEntityBudget.shared();
            assertEquals(first, RequestEntityBudget.shared());
            assertEquals(RequestEntityBudget.DEFAULT_LIMIT, first.limit());
        } finally {
            RequestEntityBudget.replaceShared(previous);
        }
    }

    @Test
    void anAddressIsItsIpv4AddressOrItsIpv6Prefix() {
        Object v4 = RequestEntityBudget.peerOf(new InetSocketAddress(InetAddress.ofLiteral("192.0.2.7"), 1));
        Object v4Again = RequestEntityBudget.peerOf(new InetSocketAddress(InetAddress.ofLiteral("192.0.2.7"), 2));
        Object v6 = RequestEntityBudget.peerOf(new InetSocketAddress(InetAddress.ofLiteral("2001:db8:0:1::5"), 1));
        Object sameSlash64 = RequestEntityBudget.peerOf(new InetSocketAddress(InetAddress.ofLiteral("2001:db8:0:1::9"), 1));
        Object otherSlash64 = RequestEntityBudget.peerOf(new InetSocketAddress(InetAddress.ofLiteral("2001:db8:0:2::5"), 1));

        assertEquals(v4, v4Again);
        assertEquals(v6, sameSlash64);
        assertNotEquals(v6, otherSlash64);
        assertNotEquals(v4, v6);
        assertNull(RequestEntityBudget.peerOf(null));
        assertNull(RequestEntityBudget.peerOf(InetSocketAddress.createUnresolved("nowhere.invalid", 1)));
        assertNull(RequestEntityBudget.peerOf(new java.net.SocketAddress() { }));
    }
}
