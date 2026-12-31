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

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

import org.junit.jupiter.api.Test;

/** The ledger of handlers that outlive their connection, by peer (BUG-20261204-02). */
class OrphanedHandlersTest {

    private static Object peer(String address) throws UnknownHostException {
        return OrphanedHandlers.peerOf(new InetSocketAddress(InetAddress.getByName(address), 443));
    }

    @Test
    void handlersAreChargedToTheirPeerUntilEachReturns() throws UnknownHostException {
        var ledger = new OrphanedHandlers();
        Object a = peer("192.0.2.1");
        ledger.charge(a, 3);
        ledger.charge(a, 2);
        assertEquals(5, ledger.count(a));
        assertEquals(0, ledger.count(peer("192.0.2.2")), "another peer");
        for (int i = 0; i < 5; i++) ledger.release(a);
        assertEquals(0, ledger.count(a));
        ledger.release(a); // nothing left: no negative count
        assertEquals(0, ledger.count(a));
    }

    @Test
    void anIpv6PeerIsItsSlash64Prefix() throws UnknownHostException {
        assertEquals(peer("2001:db8:1:2::1"), peer("2001:db8:1:2:ffff::42"));
        assertNotEquals(peer("2001:db8:1:2::1"), peer("2001:db8:1:3::1"));
    }

    @Test
    void anUnknownPeerIsNotCounted() {
        var ledger = new OrphanedHandlers();
        assertNull(OrphanedHandlers.peerOf(null));
        ledger.charge(null, 10);
        assertEquals(0, ledger.count(null));
    }

    @Test
    void byDefaultOneConnectionsWorthIsFree() throws UnknownHostException {
        var ledger = new OrphanedHandlers(null);
        Object a = peer("192.0.2.1");
        ledger.charge(a, 100);
        assertEquals(0, ledger.placesTaken(a, 100));
        ledger.charge(a, 30);
        assertEquals(30, ledger.placesTaken(a, 100));
    }

    @Test
    void theSettingSetsTheAllowance() throws UnknownHostException {
        var ledger = new OrphanedHandlers(" 500 ");
        Object a = peer("192.0.2.1");
        ledger.charge(a, 520);
        assertEquals(20, ledger.placesTaken(a, 100));
        var strict = new OrphanedHandlers("0");
        strict.charge(a, 3);
        assertEquals(3, strict.placesTaken(a, 100));
    }

    @Test
    void offChargesNothing() throws UnknownHostException {
        var ledger = new OrphanedHandlers("OFF");
        Object a = peer("192.0.2.1");
        ledger.charge(a, 1_000);
        assertEquals(0, ledger.count(a));
        assertEquals(0, ledger.placesTaken(a, 100));
        ledger.release(a); // a handler of the connection returns: nothing to release
        assertEquals(0, ledger.count(a));
    }

    @Test
    void anInvalidSettingKeepsTheDefault() throws UnknownHostException {
        for (String setting : new String[] {"-1", "many", "1e3"}) {
            var ledger = new OrphanedHandlers(setting);
            Object a = peer("192.0.2.1");
            ledger.charge(a, 150);
            assertEquals(50, ledger.placesTaken(a, 100), setting);
        }
    }
}
