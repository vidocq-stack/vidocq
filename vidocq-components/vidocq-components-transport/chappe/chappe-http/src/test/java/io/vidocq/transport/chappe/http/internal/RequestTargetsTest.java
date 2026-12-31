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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.transport.chappe.api.HttpMethod;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** The absolute-form of a request target: its authority, its path and the {@code Host} that names it (BUG-20261209-119). */
class RequestTargetsTest {

    @ParameterizedTest
    @CsvSource(
            nullValues = "null",
            value = {
                "http://h.example/a?b, h.example, /a?b",
                "HTTPS://h.example:8443, h.example:8443, /",
                "http://h.example?q, h.example, /?q",
                "http://[::1]:8080//x, [::1]:8080, //x",
                "http://h.example:, h.example:, /"
            })
    void anAbsoluteFormNamesItsAuthorityAndItsPath(String target, String authority, String pathAndQuery) {
        assertEquals(authority, RequestTargets.absoluteFormAuthority(target));
        assertEquals(pathAndQuery, RequestTargets.absoluteFormPathAndQuery(target));
        assertTrue(RequestTargets.isHttp1Target(target, HttpMethod.GET));
    }

    /** An empty host, a userinfo, no authority, a fragment, another form: no absolute-form authority. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                "http://:80/x",
                "http://:/x",
                "https://:",
                "http:///x",
                "http://a@h/x",
                "http://h/x#f",
                "http://h/a b",
                "ftp://h/x",
                "/x",
                "*"
            })
    void anythingElseNamesNone(String target) {
        assertNull(RequestTargets.absoluteFormAuthority(target));
        assertNull(RequestTargets.absoluteFormPathAndQuery(target));
        if (target != null && !target.startsWith("/") && !"*".equals(target)) {
            assertFalse(RequestTargets.isHttp1Target(target, HttpMethod.GET), target);
        }
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "null",
            value = {
                "h.example, http://h.example/x, true",
                "H.Example, http://h.example/x, true",
                "h.example:80, http://h.example/x, true",
                "h.example:, http://h.example:80/x, true",
                "h.example, http://h.example:/x, true",
                "h.example:443, https://h.example/x, true",
                "h.example, HTTPS://h.example:443, true",
                "[::1]:8080, http://[::1]:8080/x, true",
                "h.example:443, http://h.example/x, false",
                "h.example:80, https://h.example/x, false",
                "h.example:8080, http://h.example/x, false",
                "h.example, http://h.example:8080/x, false",
                "other.example, http://h.example/x, false",
                "'', http://h.example/x, false",
                "[::1], http://[::2]/x, false",
                "null, http://h.example/x, false",
                "h.example, /x, false",
                "h.example, http://:80/x, false"
            })
    void aHostNamesTheAuthorityOfTheTargetWithTheDefaultPortOfItsScheme(String host, String target, boolean names) {
        assertEquals(names, RequestTargets.hostNamesTargetAuthority(host, target));
    }

    @ParameterizedTest
    @CsvSource({"h:443, true", "[::1]:8443, true", "h:, false", "h, false", "[::1], false", "a@h:1, false"})
    void anAuthorityFormIsAHostAndAPort(String target, boolean authorityForm) {
        assertEquals(authorityForm, RequestTargets.isAuthorityForm(target));
    }
}
