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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** {@link ServerLimits}: the limits every listener applies, read from {@code http.max-connections} and its kin. */
class ServerLimitsTest {

    @Test
    void theLimitsRefuseWhatDoesNotParse() {
        var notANumber = TestConfig.of(Map.of("vidocq.http.max-connections", "many"));
        var belowMinusOne = TestConfig.of(Map.of("vidocq.http.max-connections", "-2"));
        var perAddressZero = TestConfig.of(Map.of("vidocq.http.max-connections-per-address", "0"));
        var perAddressNotANumber = TestConfig.of(Map.of("vidocq.http.max-connections-per-address", "few"));
        var notADuration = TestConfig.of(Map.of("vidocq.http.stream-idle-timeout", "5 minutes"));

        assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(notANumber));
        assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(belowMinusOne));
        assertEquals(
                "vidocq.http.max-connections-per-address is a positive number of connections, or -1 for no"
                        + " limit, got '0'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(perAddressZero))
                        .getMessage());
        assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(perAddressNotANumber));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(notADuration))
                .getMessage()
                .startsWith("vidocq.http.stream-idle-timeout is an ISO-8601 duration"));
        assertEquals(
                new ServerLimits(20, Duration.ZERO, -1, 1_048_576, 524_288),
                ServerLimits.from(TestConfig.of(Map.of(
                        "vidocq.http.max-connections",
                        " 20 ",
                        "vidocq.http.stream-idle-timeout",
                        "PT0S",
                        "vidocq.http.max-connections-per-address",
                        "-1"))));
    }

    @Test
    void theWindowsAreReadAndKeepTheDefaultsWhenUnset() {
        assertEquals(
                new ServerLimits(10_000, Duration.ofMinutes(5), 1_000, 4_194_304, 1_048_576),
                ServerLimits.from(TestConfig.of(Map.of(
                        "vidocq.http.http2-connection-window", "4194304",
                        "vidocq.http.http2-stream-window", "1048576"))));
        assertEquals(1_048_576, ServerLimits.from(TestConfig.of(Map.of())).http2ConnectionWindow());
        assertEquals(524_288, ServerLimits.from(TestConfig.of(Map.of())).http2StreamWindow());
    }

    @Test
    void theWindowsRefuseWhatDoesNotParseOrIsOutOfRange() {
        var notANumber = TestConfig.of(Map.of("vidocq.http.http2-connection-window", "1MiB"));
        var negative = TestConfig.of(Map.of("vidocq.http.http2-stream-window", "-1"));
        var tooSmall = TestConfig.of(Map.of("vidocq.http.http2-stream-window", "65534"));
        var tooLarge = TestConfig.of(Map.of("vidocq.http.http2-connection-window", "2147483648"));

        assertEquals(
                "vidocq.http.http2-connection-window is a number of bytes from 65535 to 2147483647, got '1MiB'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(notANumber))
                        .getMessage());
        assertEquals(
                "vidocq.http.http2-stream-window is a number of bytes from 65535 to 2147483647, got '-1'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(negative))
                        .getMessage());
        assertEquals(
                "vidocq.http.http2-stream-window is a number of bytes from 65535 to 2147483647, got '65534'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(tooSmall))
                        .getMessage());
        assertEquals(
                "vidocq.http.http2-connection-window is a number of bytes from 65535 to 2147483647, got"
                        + " '2147483648'",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(tooLarge))
                        .getMessage());
    }

    @Test
    void aStreamWindowWiderThanTheConnectionWindowIsRefused() {
        // the stream window keeps its default, 524288, which a connection window of 100000 cannot hold
        var wider = TestConfig.of(Map.of("vidocq.http.http2-connection-window", "100000"));

        assertEquals(
                "vidocq.http.http2-stream-window (524288) must not exceed vidocq.http.http2-connection-window"
                        + " (100000): set both",
                assertThrows(IllegalArgumentException.class, () -> ServerLimits.from(wider))
                        .getMessage());
    }
}
