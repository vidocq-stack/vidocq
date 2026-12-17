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
package io.vidocq.chappe.api.settings;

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
                new ServerLimits(20, Duration.ZERO, -1),
                ServerLimits.from(TestConfig.of(Map.of(
                        "vidocq.http.max-connections",
                        " 20 ",
                        "vidocq.http.stream-idle-timeout",
                        "PT0S",
                        "vidocq.http.max-connections-per-address",
                        "-1"))));
    }
}
