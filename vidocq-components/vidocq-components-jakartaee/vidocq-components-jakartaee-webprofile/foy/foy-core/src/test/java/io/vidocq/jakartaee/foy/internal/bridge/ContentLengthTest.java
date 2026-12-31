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
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code getContentLengthLong()} answers -1, the Servlet API's "length not known", for a Content-Length it cannot
 * read as one non-negative decimal number, instead of throwing (BUG-20261210-51).
 */
class ContentLengthTest {

    private record FakeRequest(String contentLength) implements Request {
        @Override public HttpMethod method() { return HttpMethod.POST; }
        @Override public URI uri() { return URI.create("http://localhost/x"); }
        @Override public String path() { return "/x"; }
        @Override public String query() { return null; }
        @Override public Headers headers() {
            var builder = Headers.builder().add("Host", "localhost");
            if (contentLength != null) builder.add("Content-Length", contentLength);
            return builder.build();
        }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
        @Override public HttpVersion version() { return HttpVersion.HTTP_1_1; }
        @Override public boolean isSecure() { return false; }
        @Override public InetSocketAddress remoteAddress() {
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000);
        }
        @Override public InetSocketAddress localAddress() {
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080);
        }
    }

    private static HttpServletRequestImpl request(String contentLength) {
        return new HttpServletRequestImpl(new FakeRequest(contentLength), new VidocqServletContext("/ctx"), "/ctx",
                "/x", null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "5                       | 5",
            "0                       | 0",
            "' 12 '                  | 12",
            "9223372036854775807     | 9223372036854775807",
            "'5, 5'                  | -1",
            "'5,6'                   | -1",
            "abc                     | -1",
            "-3                      | -1",
            "+5                      | -1",
            "0x10                    | -1",
            "9223372036854775808     | -1",
            "99999999999999999999999 | -1",
            "''                      | -1"
    })
    void contentLengthLongIsTheNumberOrMinusOne(String header, long expected) {
        assertEquals(expected, request(header).getContentLengthLong());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "5           | 5",
            "'5, 5'      | -1",
            "abc         | -1",
            "4294967296  | -1"
    })
    void contentLengthIsTheNumberOrMinusOne(String header, int expected) {
        assertEquals(expected, request(header).getContentLength());
    }

    @Test
    void noContentLengthIsUnknown() {
        assertEquals(-1L, request(null).getContentLengthLong());
        assertEquals(-1, request(null).getContentLength());
    }
}
