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
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code getCookies()} reads every {@code Cookie} field of the request, in order: an HTTP/2 client may
 * send one field per cookie (RFC 9113 section 8.2.3), and the session cookie must be seen whichever
 * field carries it, so that a {@code ;jsessionid=} of the URL never overrides it.
 */
class CookieFieldsTest {

    private record FakeRequest(String path, List<String> cookieFields) implements Request {
        @Override public HttpMethod method() { return HttpMethod.GET; }
        @Override public URI uri() { return URI.create("http://localhost" + path); }
        @Override public String query() { return null; }
        @Override public Headers headers() {
            var b = Headers.builder().add("Host", "localhost");
            for (String f : cookieFields) b.add("Cookie", f);
            return b.build();
        }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
        @Override public HttpVersion version() { return HttpVersion.HTTP_2; }
        @Override public boolean isSecure() { return true; }
        @Override public InetSocketAddress remoteAddress() {
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000);
        }
        @Override public InetSocketAddress localAddress() {
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), 8443);
        }
    }

    private static HttpServletRequestImpl request(String path, String... cookieFields) {
        return new HttpServletRequestImpl(new FakeRequest(path, List.of(cookieFields)),
                new VidocqServletContext("/ctx"), "/ctx", "/x", null);
    }

    @Test
    void everyCookieFieldIsParsedInOrder() {
        Cookie[] cookies = request("/ctx/x", "a=1", "b=2; c=3", "d=4").getCookies();
        assertEquals(List.of("a=1", "b=2", "c=3", "d=4"),
                Arrays.stream(cookies).map(c -> c.getName() + "=" + c.getValue()).toList());
    }

    @Test
    void theSessionCookieInALaterFieldWinsOverTheUrlId() {
        var request = request("/ctx/x;jsessionid=fromurl", "theme=dark", "JSESSIONID=fromcookie");
        request.setUrlSessionId("fromurl");
        assertEquals("fromcookie", request.getRequestedSessionId());
        assertTrue(request.isRequestedSessionIdFromCookie());
    }
}
