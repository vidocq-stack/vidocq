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
package io.vidocq.jakartaee.cassini.client.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the client waits for when nothing is set, and what each setting changes. A value of 0 switches a bound off; the
 * total deadline of a call has no default.
 */
class ClientTimeoutsTest {

    private static final String HEADERS = "io.vidocq.cassini.client.headersTimeout";
    private static final String BODY_IDLE = "io.vidocq.cassini.client.bodyIdleTimeout";
    private static final String CALL = "io.vidocq.cassini.client.callTimeout";

    private static CassiniClientConfiguration configuration() {
        return new CassiniClientConfiguration();
    }

    @Test
    void theDefaultsAreThirtySecondsToConnectAndForTheHeadersAndSixtyOfSilenceInTheBody() {
        ClientTimeouts t = ClientTimeouts.of(configuration());

        assertEquals(30_000, t.connectMs());
        assertEquals(30_000, t.headersMs());
        assertEquals(60_000, t.bodyIdleMs());
        assertEquals(0, t.callMs(), "no total deadline unless one is set");
    }

    @Test
    void aConnectTimeoutReplacesTheDefaultAndZeroSwitchesItOff() {
        CassiniClientConfiguration c = configuration();
        c.setConnectTimeoutMs(2_000);
        assertEquals(2_000, ClientTimeouts.of(c).connectMs());
        c.setConnectTimeoutMs(0);
        assertEquals(0, ClientTimeouts.of(c).connectMs());
    }

    @Test
    void theReadTimeoutBoundsTheHeadersAndTheSilenceOfTheBody() {
        CassiniClientConfiguration c = configuration();
        c.setReadTimeoutMs(5_000);
        ClientTimeouts t = ClientTimeouts.of(c);
        assertEquals(5_000, t.headersMs());
        assertEquals(5_000, t.bodyIdleMs());
        assertEquals(30_000, t.connectMs(), "the connect timeout is its own");
    }

    @Test
    void aReadTimeoutOfZeroSwitchesBothBoundsOff() {
        CassiniClientConfiguration c = configuration();
        c.setReadTimeoutMs(0);
        ClientTimeouts t = ClientTimeouts.of(c);
        assertEquals(0, t.headersMs());
        assertEquals(0, t.bodyIdleMs());
    }

    @Test
    void thePropertiesSetEachBoundAlone() {
        CassiniClientConfiguration c = configuration();
        c.setReadTimeoutMs(5_000);
        c.putProperty(HEADERS, 1_000L);
        c.putProperty(BODY_IDLE, "90000");
        c.putProperty(CALL, 120_000);
        ClientTimeouts t = ClientTimeouts.of(c);
        assertEquals(1_000, t.headersMs());
        assertEquals(90_000, t.bodyIdleMs());
        assertEquals(120_000, t.callMs());
    }

    @Test
    void aPropertyOfZeroSwitchesItsBoundOff() {
        CassiniClientConfiguration c = configuration();
        c.putProperty(HEADERS, 0);
        c.putProperty(BODY_IDLE, 0);
        c.putProperty(CALL, 0);
        ClientTimeouts t = ClientTimeouts.of(c);
        assertEquals(0, t.headersMs());
        assertEquals(0, t.bodyIdleMs());
        assertEquals(0, t.callMs());
    }

    @Test
    void aValueThatIsNoPositiveOrZeroNumberIsIgnored() {
        CassiniClientConfiguration c = configuration();
        c.putProperty(HEADERS, -5);
        c.putProperty(BODY_IDLE, "soon");
        c.putProperty(CALL, new Object());
        ClientTimeouts t = ClientTimeouts.of(c);
        assertEquals(30_000, t.headersMs());
        assertEquals(60_000, t.bodyIdleMs());
        assertEquals(0, t.callMs());
    }

    @Test
    void aSystemPropertyAppliesToEveryClientAndTheClientPropertyWinsOverIt() {
        String previous = System.getProperty(CALL);
        try {
            System.setProperty(CALL, "45000");
            assertEquals(45_000, ClientTimeouts.of(configuration()).callMs());
            CassiniClientConfiguration c = configuration();
            c.putProperty(CALL, 7_000);
            assertEquals(7_000, ClientTimeouts.of(c).callMs());
        } finally {
            if (previous == null) System.clearProperty(CALL); else System.setProperty(CALL, previous);
        }
    }

    @Test
    void theHttpClientConnectsWithinThirtySecondsUnlessTheConnectTimeoutSaysOtherwise() {
        try (CassiniClient byDefault = new CassiniClient(configuration(), null, null)) {
            assertEquals(java.util.Optional.of(java.time.Duration.ofSeconds(30)), byDefault.httpClient().connectTimeout());
        }
        CassiniClientConfiguration none = configuration();
        none.setConnectTimeoutMs(0);
        try (CassiniClient unbounded = new CassiniClient(none, null, null)) {
            assertEquals(java.util.Optional.empty(), unbounded.httpClient().connectTimeout());
        }
        CassiniClientConfiguration two = configuration();
        two.setConnectTimeoutMs(2_000);
        try (CassiniClient bounded = new CassiniClient(two, null, null)) {
            assertEquals(java.util.Optional.of(java.time.Duration.ofSeconds(2)), bounded.httpClient().connectTimeout());
        }
    }

    @Test
    void theEffectiveWaitForTheHeadersIsTheShorterOfTheHeadersTimeoutAndTheCallDeadline() {
        assertEquals(1_000, new ClientTimeouts(0, 1_000, 0, 5_000).headersWaitMs());
        assertEquals(2_000, new ClientTimeouts(0, 30_000, 0, 2_000).headersWaitMs());
        assertEquals(2_000, new ClientTimeouts(0, 0, 0, 2_000).headersWaitMs());
        assertEquals(30_000, new ClientTimeouts(0, 30_000, 0, 0).headersWaitMs());
        assertEquals(0, new ClientTimeouts(0, 0, 0, 0).headersWaitMs());
    }
}
