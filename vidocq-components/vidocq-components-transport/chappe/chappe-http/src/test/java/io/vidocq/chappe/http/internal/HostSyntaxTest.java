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
package io.vidocq.chappe.http.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A {@code Host} field value or an HTTP/2 {@code :authority} is {@code uri-host [":" port]} (RFC 9110 §7.2, RFC 3986
 * §3.2.2): nothing in it may end the authority of the URI the server builds from it (BUG-20261205-86).
 */
class HostSyntaxTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "example.org",
                "EXAMPLE.org:8080",
                "localhost:",
                "127.0.0.1",
                "127.0.0.1:65535",
                "a-b.c_d~e",
                "xn--bcher-kva.example",
                "caf%C3%A9.example",
                "a!$&'()*+,;=b",
                "[::1]",
                "[::1]:8443",
                "[::]",
                "[2001:db8::7]",
                "[2001:DB8:0:0:8:800:200C:417A]:80",
                "[1::]",
                "[::ffff:192.0.2.1]",
                "[1:2:3:4:5:6:7:8]",
                "[1:2:3:4:5:6:1.2.3.4]",
                "a%41",
                "%41:80",
                ":80",
                "[::1]:",
                ""
            })
    void anAuthorityIsAHost(String host) {
        assertTrue(HostSyntax.isHost(host), host);
        // What it accepts, the URI the request builds parses, its path where the request target put it.
        URI uri = URI.create("http://" + host + "/admin/secret?q=1");
        assertEquals("/admin/secret", uri.getRawPath(), host);
        assertEquals("q=1", uri.getRawQuery(), host);
        assertNull(uri.getRawFragment(), host);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "x/public?",
                "x/",
                "x?",
                "x#",
                "x?#",
                "user@x",
                "user:pw@x:80",
                "x y",
                "x\ty",
                "x\\y",
                "x\"y",
                "x<y>",
                "x%",
                "x%2",
                "x%zz",
                "x%4g",
                "x%g4:80",
                "x%4:80",
                "[::1]]",
                "x:8o",
                "x:80:81",
                "x:65536",
                "x:000080",
                "x:-1",
                "café.example",
                "[::1",
                "::1",
                "[]",
                "[::1]x",
                "[::1]/",
                "[::1]:80/",
                "[v1.fe]",
                "[::1%25eth0]",
                "[:::]",
                "[1:::2]",
                "[1::2::3]",
                "[1:2:3:4:5:6:7:8:9]",
                "[1:2:3:4:5:6:7]",
                "[1:2:3:4:5:6:7:8::]",
                "[12345::]",
                "[:1::]",
                "[1:]",
                "[::1.2.3]",
                "[::1.2.3.256]",
                "[::01.2.3.4]",
                "[::1.2.3.4:5]",
                "[g::]"
            })
    void anythingElseIsNot(String host) {
        assertFalse(HostSyntax.isHost(host), host);
    }

    @Test
    void noHostIsNoHost() {
        assertFalse(HostSyntax.isHost(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "https", "HTTPS", "coap+tcp", "a.b-c1"})
    void aSchemeIsALetterThenLettersDigitsPlusMinusOrDot(String scheme) {
        assertTrue(HostSyntax.isScheme(scheme), scheme);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1http", "+http", "ht tp", "http:", "http://x", "http/", "hé"})
    void aSchemeHoldsNothingElse(String scheme) {
        assertFalse(HostSyntax.isScheme(scheme), scheme);
        assertFalse(HostSyntax.isScheme(null));
    }

    /**
     * An HTTP/2 {@code :authority} and a {@code Host} field name the same entity after the normalization of
     * RFC 3986 §6.2 (RFC 9113 §8.3.1, BUG-20261206-01): the host case-insensitive, a percent-encoding equal whatever
     * the case of its hex digits, the port a number whatever its leading zeros, the default port of the scheme dropped.
     */
    @Test
    void twoSpellingsOfTheSameEntityAreTheSameEntity() {
        for (String[] triplet : new String[][] {
            {"http", "example.org", "example.org"},
            {"http", "example.org:80", "EXAMPLE.ORG"},
            {"HTTPS", "example.org:443", "EXAMPLE.ORG"},
            {"http", "example.org", "example.org:00080"},
            {"http", "example.org:", "example.org"},
            {"ftp", "example.org:21", "example.org:00021"},
            {"http", "caf%C3%A9.example", "caf%c3%a9.example"},
            {"http", "[2001:DB8::7]:8443", "[2001:db8::7]:8443"},
            {null, "example.org:8080", "EXAMPLE.ORG:8080"},
        }) {
            assertTrue(HostSyntax.sameEntity(triplet[0], triplet[1], triplet[2]), java.util.Arrays.toString(triplet));
        }
    }

    @Test
    void twoEntitiesAreNotTheSameEntity() {
        for (String[] triplet : new String[][] {
            {"http", "127.0.0.1", "evil.example"},
            {"http", "example.org:8080", "example.org:8081"},
            {"http", "example.org", "example.org:8080"},
            {"http", "example.org:8080", "example.org"},
            {"https", "example.org:80", "example.org"}, // 80 is not the default port of https
            {"http", "[::1]:8443", "[::1]"},
            {"http", "example.org", "example.org:0"},
            {"http", "exam%70le.example", "exam%71le.example"}, // two different percent-encodings
        }) {
            assertFalse(HostSyntax.sameEntity(triplet[0], triplet[1], triplet[2]), java.util.Arrays.toString(triplet));
        }
    }

    @Test
    void noEntityIsNotTheSameEntity() {
        assertFalse(HostSyntax.sameEntity("http", null, "example.org"));
        assertFalse(HostSyntax.sameEntity("http", "example.org", null));
        assertFalse(HostSyntax.sameEntity("http", "x y", "example.org"));
        assertFalse(HostSyntax.sameEntity("http", "example.org", "x y"));
        assertFalse(HostSyntax.sameEntity("http", "example.org:000080", "example.org")); // a port of six digits
    }
}
