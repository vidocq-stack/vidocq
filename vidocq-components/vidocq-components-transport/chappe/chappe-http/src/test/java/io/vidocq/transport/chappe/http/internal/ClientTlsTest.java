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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What Chappe's clients ask of TLS. */
class ClientTlsTest {

    @Test
    void theHostIsCheckedAndNamed() {
        var parameters = ClientTls.verifying(new SSLParameters(), "example.org", "http/1.1");

        assertEquals("HTTPS", parameters.getEndpointIdentificationAlgorithm());
        assertArrayEquals(new String[] {"http/1.1"}, parameters.getApplicationProtocols());
        assertEquals(List.of(new SNIHostName("example.org")), parameters.getServerNames());
    }

    /** A name may end with the dot of the DNS root, which SNI leaves out (RFC 6066 §3). */
    @Test
    void theDotOfTheRootIsNotSent() {
        var parameters = ClientTls.verifying(new SSLParameters(), "example.org.", "h2");

        assertEquals(List.of(new SNIHostName("example.org")), parameters.getServerNames());
    }

    /** RFC 6066 §3: an address is not a name, but the certificate is still checked against it. */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "::1"})
    void anAddressIsCheckedButNotNamed(String host) {
        var parameters = ClientTls.verifying(new SSLParameters(), host, "h2");

        assertEquals("HTTPS", parameters.getEndpointIdentificationAlgorithm());
        assertNull(parameters.getServerNames());
    }
}
