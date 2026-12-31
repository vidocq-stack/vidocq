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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntSupplier;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * One client address holds at most {@code maxConnectionsPerAddress} connections at once (BUG-20261216-21): its next
 * ones are closed at once, so that one host cannot take every slot of {@code maxConnections} and keep the other
 * clients out of the server.
 */
@Timeout(60)
class ConnectionLimitPerAddressTest {

    private static final byte[] GET = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    @Test
    void oneHostCannotTakeEverySlotOfTheServer() throws Exception {
        var server = (ChappeServer) new ChappeServerBuilder()
                .host("127.0.0.1")
                .port(0)
                .maxConnections(3)
                .maxConnectionsPerAddress(2)
                .handler(_ -> Response.ok("served"))
                .build();
        server.start();
        try (var first = new Socket(InetAddress.getLoopbackAddress(), server.port());
                var _ = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            awaitCount(server::connectionsInUse, 2);
            try (var third = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                third.setSoTimeout(5_000);
                // Closed by the server at once, before any request: without the limit it would wait for one, and the
                // read would time out instead.
                assertTrue(closedWithoutResponse(third.getInputStream()), "the third connection is closed");
            }
            assertEquals(2, server.connectionsInUse(), "the third connection took no slot: one is left for others");

            first.close();
            awaitCount(server::connectionsInUse, 1);
            try (var again = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                again.getOutputStream().write(GET);
                again.setSoTimeout(10_000);
                assertTrue(readStatusLine(again.getInputStream()).startsWith("HTTP/1.1 200"));
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void anExemptAddressIsCountedAgainstTheServerLimitOnly() throws Exception {
        var server = (ChappeServer) new ChappeServerBuilder()
                .host("127.0.0.1")
                .port(0)
                .maxConnectionsPerAddress(1)
                .exemptFromAddressLimit(InetAddress::isLoopbackAddress)
                .handler(_ -> Response.ok("served"))
                .build();
        server.start();
        try (var first = new Socket(InetAddress.getLoopbackAddress(), server.port());
                var second = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            awaitCount(server::connectionsInUse, 2);
            second.getOutputStream().write(GET);
            second.setSoTimeout(10_000);
            assertTrue(readStatusLine(second.getInputStream()).startsWith("HTTP/1.1 200"), "a trusted proxy");
            assertTrue(first.isConnected());
        } finally {
            server.stop();
        }
    }

    @Test
    void theExemptionCoversItsAddressesAlone() {
        var proxy = new InetSocketAddress("10.0.0.5", 1);
        var client = new InetSocketAddress("192.0.2.1", 1);
        var slots = new ConnectionSlots(
                ServerConfig.UNLIMITED_CONNECTIONS, 1, address -> address.equals(proxy.getAddress()));

        assertNull(slots.peerOf(proxy));
        assertTrue(slots.tryTake(slots.peerOf(proxy)));
        assertTrue(slots.tryTake(slots.peerOf(proxy)));
        assertTrue(slots.tryTake(slots.peerOf(client)));
        assertFalse(slots.tryTake(slots.peerOf(client)), "every other address keeps its limit");
        assertNull(slots.peerOf(InetSocketAddress.createUnresolved("unresolved.invalid", 1)));
    }

    @Test
    void theBuilderRefusesANullExemption() {
        var builder = new ChappeServerBuilder();

        assertThrows(NullPointerException.class, () -> builder.exemptFromAddressLimit(null));
    }

    @Test
    void aWarningNamesAnIpv4AddressAndTheSlash64OfAnIpv6One() {
        assertEquals("192.0.2.1", ConnectionSlots.describe(new InetSocketAddress("192.0.2.1", 1)));
        assertEquals("2001:db8:1:2::/64", ConnectionSlots.describe(new InetSocketAddress("2001:db8:1:2:abcd::9", 1)));
        assertEquals("ffff:0:a:fe80::/64", ConnectionSlots.describe(new InetSocketAddress("ffff:0:a:fe80:1::9", 1)));
        assertEquals("an unknown address", ConnectionSlots.describe(null));
        assertEquals(
                "an unknown address", ConnectionSlots.describe(InetSocketAddress.createUnresolved("x.invalid", 1)));
    }

    @Test
    void theSlotsOfOneAddressLeaveTheOthersIn() {
        var slots = new ConnectionSlots(3, 2, ConnectionSlots.NO_EXEMPTION);
        var attacker = new InetSocketAddress("192.0.2.1", 40_000);
        var other = new InetSocketAddress("198.51.100.7", 40_000);

        assertTrue(slots.tryTake(slots.peerOf(attacker)));
        assertTrue(slots.tryTake(slots.peerOf(attacker)));
        assertFalse(slots.tryTake(slots.peerOf(attacker)), "the address holds its two connections");
        assertEquals(2, slots.taken());
        assertTrue(slots.free(), "the refused connection took no slot");
        assertTrue(slots.tryTake(slots.peerOf(other)));
        assertEquals(3, slots.taken());

        slots.giveBack(slots.peerOf(attacker));
        assertEquals(1, slots.taken(slots.peerOf(attacker)));
        assertTrue(slots.tryTake(slots.peerOf(attacker)), "one of its connections ended");
    }

    @Test
    void anIpv6HostIsItsSlash64() throws IOException {
        var slots = new ConnectionSlots(ServerConfig.UNLIMITED_CONNECTIONS, 1, ConnectionSlots.NO_EXEMPTION);
        var one = (Inet6Address) InetAddress.getByName("2001:db8:1:2::1");
        var sameSite = (Inet6Address) InetAddress.getByName("2001:db8:1:2:ffff::9");
        var otherSite = (Inet6Address) InetAddress.getByName("2001:db8:1:3::1");

        assertTrue(slots.tryTake(slots.peerOf(new InetSocketAddress(one, 1))));
        assertFalse(slots.tryTake(slots.peerOf(new InetSocketAddress(sameSite, 2))));
        assertTrue(slots.tryTake(slots.peerOf(new InetSocketAddress(otherSite, 3))));
    }

    @Test
    void anUnknownAddressIsCountedAgainstTheServerLimitOnly() {
        var slots = new ConnectionSlots(ServerConfig.UNLIMITED_CONNECTIONS, 1, ConnectionSlots.NO_EXEMPTION);

        assertTrue(slots.tryTake(slots.peerOf(null)));
        assertTrue(slots.tryTake(slots.peerOf(null)));
        assertEquals(2, slots.taken());
        slots.giveBack(null);
        assertEquals(1, slots.taken());
    }

    @Test
    void noLimitPerAddressCountsNoAddress() {
        var slots = new ConnectionSlots(
                ServerConfig.UNLIMITED_CONNECTIONS, ServerConfig.UNLIMITED_CONNECTIONS, ConnectionSlots.NO_EXEMPTION);
        Object peer = slots.peerOf(new InetSocketAddress("192.0.2.1", 1));

        for (int i = 0; i < 5_000; i++) {
            assertTrue(slots.tryTake(peer));
        }
        assertEquals(0, slots.taken(peer), "nothing is kept per address when there is no limit");
        assertEquals(5_000, slots.taken());
    }

    @Test
    void anAddressLeavesTheCountWithItsLastConnection() {
        var slots = new ConnectionSlots(ServerConfig.UNLIMITED_CONNECTIONS, 5, ConnectionSlots.NO_EXEMPTION);
        Object peer = slots.peerOf(new InetSocketAddress("192.0.2.1", 1));

        assertTrue(slots.tryTake(peer));
        slots.giveBack(peer);
        slots.giveBack(peer); // a second give-back changes nothing
        assertEquals(0, slots.taken(peer));
        assertEquals(0, slots.addressesCounted());
    }

    @Test
    void theBuilderDefaultsToOneThousandAndTakesMinusOneForNoLimit() {
        Server byDefault = new ChappeServerBuilder().handler(_ -> Response.ok()).build();
        Server unlimited = new ChappeServerBuilder()
                .maxConnectionsPerAddress(ServerConfig.UNLIMITED_CONNECTIONS)
                .handler(_ -> Response.ok())
                .build();

        assertEquals(1_000, byDefault.config().maxConnectionsPerAddress());
        assertEquals(-1, unlimited.config().maxConnectionsPerAddress());
        assertEquals(Duration.ofMinutes(5), unlimited.config().streamIdleTimeout());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2})
    void theBuilderRefusesZeroAndBelowMinusOne(int max) {
        var builder = new ChappeServerBuilder();

        var e = assertThrows(IllegalArgumentException.class, () -> builder.maxConnectionsPerAddress(max));
        assertEquals("maxConnectionsPerAddress must be positive, or -1 for no limit, got " + max, e.getMessage());
    }

    /**
     * Whether the server closed the connection, with a reset or an end of stream, before any byte of a response;
     * {@code false} when the read timed out, the connection still open.
     */
    private static boolean closedWithoutResponse(InputStream in) {
        try {
            return in.read() == -1;
        } catch (SocketTimeoutException _) {
            return false; // nothing closed it
        } catch (IOException _) {
            return true; // a reset
        }
    }

    private static String readStatusLine(InputStream in) throws IOException {
        var line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1 && b != '\r') line.append((char) b);
        return line.toString();
    }

    /** Waits up to 10 s for {@code count} to read {@code expected}. */
    private static void awaitCount(IntSupplier count, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (count.getAsInt() != expected) {
            assertTrue(
                    System.nanoTime() < deadline, "connections in use: " + count.getAsInt() + ", expected " + expected);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }
}
