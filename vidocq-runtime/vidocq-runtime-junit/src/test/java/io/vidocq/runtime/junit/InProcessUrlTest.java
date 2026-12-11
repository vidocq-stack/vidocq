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
package io.vidocq.runtime.junit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The URL of the application names the host its listener is bound to. */
class InProcessUrlTest {

    @Test
    void anIpv4HostIsAsGiven() {
        assertEquals("http://127.0.0.1:8081", InProcessApplications.baseUrl("127.0.0.1", 8081).toString());
    }

    @Test
    void anIpv6HostIsBracketed() {
        assertEquals("http://[::1]:8081", InProcessApplications.baseUrl("::1", 8081).toString());
    }

    @Test
    void aBracketedIpv6HostIsKept() {
        assertEquals("http://[::1]:8081", InProcessApplications.baseUrl("[::1]", 8081).toString());
    }

    @Test
    void anEmptyHostIsReachedOnTheLoopback() {
        assertEquals("http://127.0.0.1:8081", InProcessApplications.baseUrl("", 8081).toString());
    }

    @Test
    void theIpv6WildcardIsReachedOnTheLoopback() {
        assertEquals("http://127.0.0.1:8081", InProcessApplications.baseUrl("::", 8081).toString());
    }

    @Test
    void aWildcardHostIsReachedOnTheLoopback() {
        assertEquals("http://127.0.0.1:8081", InProcessApplications.baseUrl("0.0.0.0", 8081).toString());
    }
}
