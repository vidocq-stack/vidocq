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
import io.vidocq.transport.chappe.api.TlsInfo;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code getServerName}, {@code getServerPort} and {@code getRequestURL} from the {@code Host} header, and what
 * {@code getServletConnection} says of a request that is secure without a TLS connection (BUG-20261129-01).
 */
class ServerNameAndPortTest {

    /** A request received on {@code 127.0.0.1:8080}. */
    record FakeRequest(String host, boolean isSecure, Optional<TlsInfo> tls) implements Request {
        @Override public HttpMethod method() { return HttpMethod.GET; }
        @Override public URI uri() { return URI.create("/ctx/x"); }
        @Override public String path() { return "/ctx/x"; }
        @Override public String query() { return null; }
        @Override public HttpVersion version() { return HttpVersion.HTTP_2; }
        @Override public Headers headers() { return host == null ? Headers.empty() : Headers.of("Host", host); }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
        @Override public InetSocketAddress localAddress() {
            return new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 8080);
        }
    }

    private static HttpServletRequestImpl request(String host, boolean secure) {
        return new HttpServletRequestImpl(new FakeRequest(host, secure, Optional.empty()),
                new VidocqServletContext("/ctx"), "/ctx", "/x", null);
    }

    @Test
    void theHostHeaderNamesTheServerAndItsPort() {
        HttpServletRequestImpl request = request("shop.example:8443", true);

        assertEquals("shop.example", request.getServerName());
        assertEquals(8443, request.getServerPort());
        assertEquals("https://shop.example:8443/ctx/x", request.getRequestURL().toString());
    }

    @Test
    void aHostWithoutAPortIsOnTheDefaultPortOfTheScheme() {
        // RFC 9110 section 4.2: the client reached port 80 or 443, whatever port the listener bound behind a
        // proxy or a port mapping.
        assertEquals(80, request("shop.example", false).getServerPort());
        assertEquals("http://shop.example/ctx/x", request("shop.example", false).getRequestURL().toString());
        assertEquals(443, request("shop.example", true).getServerPort());
        assertEquals("https://shop.example/ctx/x", request("shop.example", true).getRequestURL().toString());
        assertEquals(443, request("shop.example:", true).getServerPort());
    }

    @Test
    void withoutAHostHeaderTheAddressOfTheListenerAnswers() {
        HttpServletRequestImpl request = request(null, false);

        assertEquals("127.0.0.1", request.getServerName());
        assertEquals(8080, request.getServerPort());
    }

    @Test
    void anIpv6HostKeepsItsBrackets() {
        assertEquals("[2001:db8::1]", request("[2001:db8::1]:8443", true).getServerName());
        assertEquals(8443, request("[2001:db8::1]:8443", true).getServerPort());
        assertEquals("[::1]", request("[::1]", false).getServerName());
        assertEquals(80, request("[::1]", false).getServerPort());
        assertEquals("http://[::1]:8080/ctx/x", request("[::1]:8080", false).getRequestURL().toString());
    }

    @Test
    void aPortThatIsNoneNeverFailsTheRequest() {
        for (String host : List.of("shop.example:http", "shop.example:-1", "shop.example:99999",
                "shop.example:80:80", "shop.example:12345678901")) {
            assertEquals(8080, request(host, false).getServerPort(), host);
            assertEquals("shop.example", request(host, false).getServerName(), host);
        }
    }

    @Test
    void theServletConnectionIsTheOneOfTheLastHop() {
        // A trusted proxy ended TLS: the request is secure, the connection it arrived on is not.
        var forwardedAsHttps = request("shop.example", true).getServletConnection();
        assertFalse(forwardedAsHttps.isSecure());
        assertEquals("h2c", forwardedAsHttps.getProtocol());

        TlsInfo session = new TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256", new byte[] {1}, List.of());
        var overTls = new HttpServletRequestImpl(new FakeRequest("shop.example", true, Optional.of(session)),
                new VidocqServletContext("/ctx"), "/ctx", "/x", null).getServletConnection();
        assertTrue(overTls.isSecure());
        assertEquals("h2", overTls.getProtocol());
    }
}
