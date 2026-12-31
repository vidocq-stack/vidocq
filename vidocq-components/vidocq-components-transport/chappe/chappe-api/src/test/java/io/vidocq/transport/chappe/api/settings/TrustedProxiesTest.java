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
package io.vidocq.transport.chappe.api.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The addresses and CIDR ranges of {@code vidocq.http.proxy.trusted}. */
class TrustedProxiesTest {

    private static final String KEY = "vidocq.http.proxy.trusted";

    @Test
    void anAddressIsTrustedAlone() {
        TrustedProxies trusted = TrustedProxies.parse(KEY, "192.168.1.10");

        assertTrue(trusted.contains(address("192.168.1.10")));
        assertFalse(trusted.contains(address("192.168.1.11")));
        assertFalse(trusted.contains(null));
    }

    @Test
    void anIpv4RangeHoldsItsAddressesOnly() {
        TrustedProxies trusted = TrustedProxies.parse(KEY, "10.0.0.0/8, 172.16.0.0/12 ,192.168.4.0/22");

        assertTrue(trusted.contains(address("10.255.255.255")));
        assertFalse(trusted.contains(address("11.0.0.0")));
        assertTrue(trusted.contains(address("172.31.255.255")));
        assertFalse(trusted.contains(address("172.32.0.0")));
        assertTrue(trusted.contains(address("192.168.7.255")));
        assertFalse(trusted.contains(address("192.168.8.0")));
        assertEquals("10.0.0.0/8, 172.16.0.0/12, 192.168.4.0/22", trusted.describe());
    }

    @Test
    void anIpv6RangeHoldsItsAddressesOnly() {
        TrustedProxies trusted = TrustedProxies.parse(KEY, "::1, fd00::/8, 2001:db8:0:8000::/49");

        assertTrue(trusted.contains(address("::1")));
        assertFalse(trusted.contains(address("::2")));
        assertTrue(trusted.contains(address("fdff::1")));
        assertFalse(trusted.contains(address("fe00::1")));
        assertTrue(trusted.contains(address("2001:db8:0:ffff::1")));
        assertFalse(trusted.contains(address("2001:db8:0:7fff::1")));
    }

    @Test
    void aRangeOfOneFamilyHoldsNoAddressOfTheOther() {
        assertFalse(TrustedProxies.parse(KEY, "0.0.0.0/0").contains(address("::1")));
        assertFalse(TrustedProxies.parse(KEY, "::/0").contains(address("127.0.0.1")));
        // an IPv4-mapped address is the IPv4 address it maps
        assertTrue(TrustedProxies.parse(KEY, "::ffff:10.0.0.1").contains(address("10.0.0.1")));
    }

    @Test
    void theBitsAfterThePrefixAreNotCompared() {
        assertTrue(TrustedProxies.parse(KEY, "10.1.2.3/8").contains(address("10.200.0.1")));
    }

    @Test
    void aRangeThatHoldsEveryAddressIsSaid() {
        assertTrue(TrustedProxies.parse(KEY, "10.0.0.0/8, 0.0.0.0/0").trustsEveryAddress());
        assertTrue(TrustedProxies.parse(KEY, "::/0").trustsEveryAddress());
        assertFalse(TrustedProxies.parse(KEY, "10.0.0.0/8, ::1").trustsEveryAddress());
    }

    @Test
    void anEntryThatIsNoAddressOrRangeIsRefusedWithItsKey() {
        for (String value : List.of(
                "proxy.example.com",
                "localhost",
                "10.0.0.0/33",
                "::1/129",
                "10.0.0.0/-1",
                "10.0.0.0/+8",
                "10.0.0.0/x",
                "10.0.0.0/",
                "10.0.0/8",
                "*",
                "[::1]")) {
            IllegalArgumentException refused =
                    assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse(KEY, value), value);

            assertTrue(refused.getMessage().startsWith(KEY + ": "), refused.getMessage());
            assertTrue(refused.getMessage().contains("'" + value + "'"), refused.getMessage());
        }
    }

    @Test
    void anEmptyListIsRefused() {
        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> TrustedProxies.parse(KEY, " , "));

        assertTrue(refused.getMessage().startsWith(KEY + " names no address"), refused.getMessage());
    }

    private static InetAddress address(String literal) {
        return InetAddress.ofLiteral(literal);
    }
}
