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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ExchangeHold#connectionReused} reads {@code Connection} as a list of tokens, on one line or several
 * ({@code |} separates the lines here), with the OWS around each one (BUG-20261209-122 in chappe). The wire test
 * {@link ExchangeHoldConnectionReuseTest} pins it to chappe's own decision.
 */
class ExchangeHoldConnectionTokensTest {

    record FakeRequest(HttpVersion version, Headers headers) implements Request {
        @Override public HttpMethod method() { return HttpMethod.GET; }
        @Override public URI uri() { return URI.create("/"); }
        @Override public String path() { return "/"; }
        @Override public String query() { return null; }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
    }

    @ParameterizedTest(name = "{0} Connection: {1}")
    @CsvSource({
            "HTTP_1_1, none, true",
            "HTTP_1_1, ' close ', false",
            "HTTP_1_1, '\tTE ,\tCLOSE', false",
            "HTTP_1_1, TE|close, false",
            "HTTP_1_1, 'closed, xclose', true",
            "HTTP_1_1, ',', true",
            "HTTP_1_0, none, false",
            "HTTP_1_0, 'TE, keep-alive', true",
            "HTTP_1_0, keep-alive|close, false",
            "HTTP_1_0, TE, false"
    })
    void connectionIsAListOfTokens(HttpVersion version, String connection, boolean reused) {
        var headers = Headers.builder();
        if (!"none".equals(connection)) {
            for (String line : connection.split("\\|", -1)) {
                headers.add("Connection", line);
            }
        }
        assertEquals(reused, ExchangeHold.connectionReused(new FakeRequest(version, headers.build())));
    }
}
