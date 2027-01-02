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
package io.vidocq.transport.chappe.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;

import io.vidocq.transport.chappe.api.ConnectionShares;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;

/**
 * The IPv6 prefixes wider than the /64 of a client have ceilings of their own, and the ceilings shrink as the server
 * nears {@code maxConnections} (BUG-20270102-04): a host with many /64 prefixes, or many hosts, cannot take every
 * slot with a share each.
 */
class ConnectionSlotsSharesTest {

    private static final int NO_LIMIT = ServerConfig.UNLIMITED_CONNECTIONS;

    private static InetSocketAddress at(String address) {
        return new InetSocketAddress(address, 40_000);
    }

    private static ConnectionShares shares(int prefix56, int prefix48, int shrinkFrom, int floor) {
        return new ConnectionShares(prefix56, prefix48, shrinkFrom, floor);
    }

    private static ConnectionSlots slots(int max, int perAddress, ConnectionShares shares) {
        return new ConnectionSlots(max, perAddress, ConnectionSlots.NO_EXEMPTION, shares);
    }

    @Test
    void theSlash64PrefixesOfOneSlash56ShareItsCeiling() {
        var slots = slots(NO_LIMIT, 1_000, shares(3, NO_LIMIT, 100, 10));

        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:200::1"))));
        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:201::1"))));
        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:2ff::1"))));
        Object fourth = slots.peerOf(at("2001:db8:1:202::1"));

        assertFalse(slots.tryTake(fourth), "a fourth /64 of the same /56");
        assertEquals("maxConnectionsPerIpv6Prefix56 reached (3) by 2001:db8:1:200::/56", slots.limitReached(fourth));
        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:300::1"))), "another /56 keeps its own ceiling");
        assertEquals(4, slots.taken());
    }

    @Test
    void theSlash56PrefixesOfOneSlash48ShareItsCeiling() {
        var slots = slots(NO_LIMIT, 1_000, shares(NO_LIMIT, 2, 100, 10));

        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:100::1"))));
        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:200::1"))));
        Object third = slots.peerOf(at("2001:db8:1:300::1"));

        assertFalse(slots.tryTake(third));
        assertEquals("maxConnectionsPerIpv6Prefix48 reached (2) by 2001:db8:1::/48", slots.limitReached(third));
        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:2:100::1"))), "another /48");
    }

    @Test
    void aConnectionThatEndsGivesBackItsPrefixes() {
        var slots = slots(NO_LIMIT, 1_000, shares(1, 1, 100, 10));
        Object first = slots.peerOf(at("2001:db8:1:200::1"));
        Object second = slots.peerOf(at("2001:db8:1:201::1"));

        assertTrue(slots.tryTake(first));
        assertFalse(slots.tryTake(second));
        slots.giveBack(first);

        assertTrue(slots.tryTake(second), "the /56 is free again");
    }

    @Test
    void anIpv4ClientIsCountedUnderItsAddressAlone() {
        var slots = slots(NO_LIMIT, 2, shares(1, 1, 100, 10));

        assertTrue(slots.tryTake(slots.peerOf(at("192.0.2.1"))));
        assertTrue(slots.tryTake(slots.peerOf(at("192.0.2.2"))));
        assertTrue(slots.tryTake(slots.peerOf(at("192.0.2.1"))));
        Object refused = slots.peerOf(at("192.0.2.1"));
        assertFalse(slots.tryTake(refused));
        assertEquals("maxConnectionsPerAddress reached (2) by 192.0.2.1", slots.limitReached(refused));
    }

    @Test
    void thePrefixesAreNotCountedWhenTheAddressHasNoLimit() {
        var slots = slots(NO_LIMIT, NO_LIMIT, shares(1, 1, 100, 10));

        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:200::1"))));
        assertTrue(slots.tryTake(slots.peerOf(at("2001:db8:1:201::1"))));
    }

    @Test
    void theCeilingsFallInAStraightLineFromTheKneeToTheFloor() {
        var slots = slots(100, 40, shares(NO_LIMIT, NO_LIMIT, 50, 10));
        int[][] expected = {{0, 40}, {50, 40}, {60, 32}, {75, 20}, {90, 8}, {99, 4}, {100, 4}};
        int taken = 0;

        for (int[] point : expected) {
            for (; taken < point[0]; taken++) assertTrue(slots.tryTake(null));
            assertEquals(point[1], slots.limitPerAddress(), "with " + point[0] + " of 100 connections taken");
        }
    }

    @Test
    void aClientOverTheShrunkCeilingKeepsItsConnectionsAndTakesNoMore() {
        var slots = slots(100, 40, shares(NO_LIMIT, NO_LIMIT, 50, 10));
        Object client = slots.peerOf(at("192.0.2.1"));
        for (int i = 0; i < 30; i++) assertTrue(slots.tryTake(client));
        for (int i = 0; i < 60; i++) assertTrue(slots.tryTake(null));

        assertFalse(slots.tryTake(client), "90 connections taken: the ceiling is 8, and the client holds 30");
        assertEquals(30, slots.taken(client), "what it holds is kept");
        Object other = slots.peerOf(at("192.0.2.2"));
        // each connection it takes shrinks the ceiling a little more: 8, 7, 6, 5, then 4 with 4 held
        for (int i = 0; i < 4; i++) assertTrue(slots.tryTake(other), "connection " + i);
        assertFalse(slots.tryTake(other));
        assertEquals("maxConnectionsPerAddress reached (4) by 192.0.2.2", slots.limitReached(other));
    }

    @Test
    void theCeilingNeverFallsBelowItsFloor() {
        var slots = slots(100, 40, shares(NO_LIMIT, NO_LIMIT, 50, 10));
        for (int i = 0; i < 99; i++) assertTrue(slots.tryTake(null));
        Object client = slots.peerOf(at("192.0.2.1"));

        assertTrue(slots.tryTake(client), "at 99 of 100: 40 * 1 / 50 is 0, and the floor is 10 % of 40, 4");
        assertEquals(4, slots.limitPerAddress());
    }

    @Test
    void aHundredPercentNeverShrinksAndAnUnlimitedServerNeitherDoes() {
        var never = slots(100, 40, shares(NO_LIMIT, NO_LIMIT, 100, 10));
        for (int i = 0; i < 60; i++) assertTrue(never.tryTake(null));
        Object client = never.peerOf(at("192.0.2.1"));
        for (int i = 0; i < 40; i++) assertTrue(never.tryTake(client));
        assertFalse(never.tryTake(client));

        var unlimited = slots(NO_LIMIT, 40, shares(NO_LIMIT, NO_LIMIT, 1, 1));
        for (int i = 0; i < 5_000; i++) assertTrue(unlimited.tryTake(null));
        Object other = unlimited.peerOf(at("192.0.2.1"));
        for (int i = 0; i < 40; i++) assertTrue(unlimited.tryTake(other));
        assertFalse(unlimited.tryTake(other));
    }

    @Test
    void anAddressWithoutAKnownPrefixIsNotRefused() {
        var slots = slots(NO_LIMIT, 1, shares(1, 1, 100, 10));

        assertNull(slots.limitReached(null));
        assertNull(slots.limitReached(slots.peerOf(at("192.0.2.1"))), "it holds nothing yet");
    }
}
