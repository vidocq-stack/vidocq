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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The query string is decoded as the WHATWG URL Standard decodes {@code application/x-www-form-urlencoded}: a
 * {@code +} is a space, a {@code %} followed by two hex digits is a byte, and a {@code %} that does not start such an
 * escape stays as it is. A malformed escape is the client's text, not a failure of the server: {@code URLDecoder}
 * threw on it, and a handler that read the query was answered 500.
 */
class HttpRequestImplQueryParamsTest {

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "a=%zz|%zz",
                "a=%4|%4",
                "a=%|%",
                "a=%%41|%A",
                "a=x%2|x%2",
                "a=%g1%41|%g1A",
                "a=%41%zz%42|A%zzB",
                "a=caf%C3%A9|café",
                "a=caf%c3%a9|café",
                "a=a+b|a b",
                "a=a%2Bb|a+b",
                "a=plain|plain"
            })
    void aValueIsDecodedAndAMalformedEscapeKeptAsItIs(String query, String expected) {
        assertEquals(expected, request("/q?" + query).queryParams().get("a"));
    }

    @Test
    void aMalformedEscapeInANameIsKeptAsItIs() {
        assertEquals(
                Map.of("%zz", "1", "k%", "", "n", "%E9"),
                request("/q?%zz=1&k%&n=%25E9").queryParams());
    }

    @Test
    void bytesThatAreNotUtf8BecomeTheReplacementCharacter() {
        assertEquals("�x", request("/q?a=%E9x").queryParams().get("a"));
    }

    @Test
    void aWellFormedQueryIsDecodedAsBefore() {
        assertEquals(
                Map.of("name", "John Doe", "tag", "a&b", "empty", ""),
                request("/q?name=John%20Doe&tag=a%26b&empty=").queryParams());
    }

    private static HttpRequestImpl request(String target) {
        var request = new HttpRequestImpl();
        request.setRawUri(target);
        return request;
    }
}
