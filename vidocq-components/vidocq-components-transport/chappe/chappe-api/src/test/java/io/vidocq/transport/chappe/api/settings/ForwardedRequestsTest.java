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
package io.vidocq.transport.chappe.api.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;

/**
 * What a handler sees of a request on a listener that trusts proxies, without sockets: the peers are
 * {@code 10.0.0.0/8} for the trusted proxies and {@code 203.0.113.0/24} for the clients.
 */
class ForwardedRequestsTest {

    private static final String PROXY = "10.0.0.1";
    private static final String CLIENT = "203.0.113.9";
    private static final String HOST = "Host";

    // ---------------------------------------------------------------- a peer that is not a trusted proxy

    @Test
    void aClientCannotSayWhereItComesFrom() {
        Request seen = forwarded(ProxyRequest.from(
                CLIENT, HOST, "internal:8080", "Forwarded", "for=192.0.2.1;proto=https;host=evil.example"));

        assertEquals("http|false|203.0.113.9:40000|internal:8080", view(seen));
    }

    @Test
    void theForwardingHeadersOfAClientAreRemovedWhateverTheStyle() {
        for (ForwardedRequests handler : List.of(handler("forwarded"), handler("x-forwarded"))) {
            Request seen = handler.view(ProxyRequest.from(
                    CLIENT,
                    HOST,
                    "internal:8080",
                    "forwarded",
                    "for=192.0.2.1",
                    "X-Forwarded-For",
                    "192.0.2.1",
                    "x-forwarded-proto",
                    "https",
                    "X-Forwarded-Host",
                    "evil.example",
                    "X-Forwarded-Port",
                    "443",
                    "X-Forwarded-Prefix",
                    "/evil",
                    "Accept",
                    "*/*"));

            assertEquals("http|false|203.0.113.9:40000|internal:8080", view(seen));
            assertEquals(List.of(HOST, "Accept"), names(seen));
            assertEquals(Optional.empty(), seen.header("X-Forwarded-For"));
            assertEquals(Optional.of("*/*"), seen.header("Accept"));
        }
    }

    @Test
    void aRequestWithoutForwardingHeadersIsHandedOverAsItIs() {
        ProxyRequest fromClient = ProxyRequest.from(CLIENT, HOST, "internal:8080");
        ProxyRequest fromProxy = ProxyRequest.from(PROXY, HOST, "internal:8080");

        assertSame(fromClient, forwarded(fromClient));
        assertSame(fromProxy, forwarded(fromProxy));
        assertSame(fromProxy, handler("x-forwarded").view(fromProxy));
    }

    @Test
    void aPeerWithoutAnAddressIsNoProxy() {
        ProxyRequest request = new ProxyRequest(
                null,
                false,
                ProxyRequest.from(PROXY, "Forwarded", "proto=https").headers());

        assertFalse(forwarded(request).isSecure());
        assertEquals(Optional.empty(), forwarded(request).header("Forwarded"));
    }

    // ---------------------------------------------------------------- Forwarded

    @Test
    void aTrustedProxySaysTheSchemeTheClientAndTheHost() {
        Request seen = forwarded(ProxyRequest.from(
                PROXY, HOST, "internal:8080", "Forwarded", "for=203.0.113.9;proto=https;host=shop.example"));

        assertEquals("https|true|203.0.113.9:0|shop.example", view(seen));
        assertEquals(Optional.empty(), seen.tls(), "the connection of the last hop is still plain");
        assertTrue(seen instanceof ProxiedRequest proxied && proxied.forwarded());
        // what the proxy wrote is still there for the application
        assertEquals(Optional.of("for=203.0.113.9;proto=https;host=shop.example"), seen.header("Forwarded"));
    }

    @Test
    void theClientKeepsItsPortAndAnIpv6Address() {
        Request seen = forwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "Forwarded",
                "for=\"[2001:db8::17]:4711\";proto=https;host=\"shop.example:8443\""));

        assertEquals("https|true|[2001:db8:0:0:0:0:0:17]:4711|shop.example:8443", view(seen));
    }

    @Test
    void whatIsNotForwardedIsWhatTheConnectionSays() {
        assertEquals(
                "http|false|203.0.113.9:0|internal:8080",
                view(forwarded(ProxyRequest.from(PROXY, HOST, "internal:8080", "Forwarded", "for=203.0.113.9"))));
        assertEquals(
                "https|true|10.0.0.1:40000|internal:8080",
                view(forwarded(ProxyRequest.from(PROXY, HOST, "internal:8080", "Forwarded", "proto=https"))));
        assertEquals(
                "https|true|203.0.113.9:0|internal:8443",
                view(forwarded(ProxyRequest.of(PROXY, true, HOST, "internal:8443", "Forwarded", "for=203.0.113.9"))));
    }

    @Test
    void aTlsListenerSeesAsPlainARequestForwardedAsHttp() {
        Request seen = forwarded(ProxyRequest.of(
                PROXY, true, HOST, "internal:8443", "Forwarded", "for=203.0.113.9;proto=http;host=shop.example"));

        assertEquals("http|false|203.0.113.9:0|shop.example", view(seen));
    }

    @Test
    void theChainIsWalkedFromTheEndOverTheTrustedProxies() {
        // client -> 10.0.0.3 (edge) -> 10.0.0.2 -> 10.0.0.1 (peer)
        Request seen = forwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "Forwarded",
                "for=203.0.113.9;proto=https;host=shop.example, for=10.0.0.3;proto=http;host=edge.internal,"
                        + " for=10.0.0.2;proto=http;host=mid.internal"));

        assertEquals("https|true|203.0.113.9:0|shop.example", view(seen));
    }

    @Test
    void whatTheClientWroteBeforeTheTrustedPartIsNotRead() {
        // The client sent the first element; the edge proxy 10.0.0.1 appended the second.
        Request seen = forwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "Forwarded",
                "for=192.0.2.1;proto=https;host=evil.example, for=203.0.113.9;proto=http;host=shop.example"));

        assertEquals("http|false|203.0.113.9:0|shop.example", view(seen));
    }

    @Test
    void aQuoteTheClientLeftOpenDoesNotHideIt() {
        Request seen = forwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "Forwarded",
                "for=192.0.2.1;host=\"",
                "Forwarded",
                "for=203.0.113.9;proto=https;host=shop.example"));

        assertEquals("https|true|203.0.113.9:0|shop.example", view(seen));
    }

    @Test
    void whenEveryHopIsTrustedTheFarthestIsTheClient() {
        Request seen = forwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "Forwarded",
                "for=10.0.0.7;proto=https;host=shop.internal, for=10.0.0.2"));

        assertEquals("https|true|10.0.0.7:0|shop.internal", view(seen));
    }

    @Test
    void aClientThatIsHiddenLeavesTheLastProxyThatCouldBeNamed() {
        assertEquals(
                "https|true|10.0.0.1:40000|shop.example",
                view(forwarded(ProxyRequest.from(
                        PROXY, HOST, "internal:8080", "Forwarded", "for=_hidden;proto=https;host=shop.example"))));
        assertEquals(
                "https|true|10.0.0.2:0|shop.example",
                view(forwarded(ProxyRequest.from(
                        PROXY,
                        HOST,
                        "internal:8080",
                        "Forwarded",
                        "for=unknown;proto=https;host=shop.example, for=10.0.0.2"))));
    }

    @Test
    void theForwardedHeaderIgnoresTheXForwardedOnes() {
        Request seen = forwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "X-Forwarded-For",
                "192.0.2.1",
                "X-Forwarded-Proto",
                "https",
                "X-Forwarded-Host",
                "evil.example"));

        assertEquals("http|false|10.0.0.1:40000|internal:8080", view(seen));
    }

    // ---------------------------------------------------------------- X-Forwarded-*

    @Test
    void theXForwardedHeadersSayTheSchemeTheClientTheHostAndThePort() {
        Request seen = xForwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "X-Forwarded-For",
                CLIENT,
                "X-Forwarded-Proto",
                "https",
                "X-Forwarded-Host",
                "shop.example",
                "X-Forwarded-Port",
                "8443"));

        assertEquals("https|true|203.0.113.9:0|shop.example:8443", view(seen));
    }

    @Test
    void theDefaultPortOfTheSchemeIsLeftOutOfTheHost() {
        assertEquals(
                "https|true|203.0.113.9:0|shop.example",
                view(xForwarded(ProxyRequest.from(
                        PROXY,
                        HOST,
                        "internal:8080",
                        "X-Forwarded-For",
                        CLIENT,
                        "X-Forwarded-Proto",
                        "https",
                        "X-Forwarded-Host",
                        "shop.example:8443",
                        "X-Forwarded-Port",
                        "443"))));
        assertEquals(
                "http|false|10.0.0.1:40000|internal",
                view(xForwarded(ProxyRequest.from(PROXY, HOST, "internal:8080", "X-Forwarded-Port", "80"))));
        // a proxy that keeps the Host header and says the scheme only
        assertEquals(
                "https|true|10.0.0.1:40000|shop.example",
                view(xForwarded(ProxyRequest.from(PROXY, HOST, "shop.example", "X-Forwarded-Proto", "https"))));
    }

    @Test
    void theXForwardedHeadersIgnoreTheForwardedOne() {
        Request seen = xForwarded(ProxyRequest.from(
                PROXY, HOST, "internal:8080", "Forwarded", "for=192.0.2.1;proto=https;host=evil.example"));

        assertEquals("http|false|10.0.0.1:40000|internal:8080", view(seen));
    }

    @Test
    void theXForwardedForChainIsWalkedFromTheEndOverTheTrustedProxies() {
        // The client sent "192.0.2.1"; the edge appended the client, the next proxy appended the edge.
        Request seen = xForwarded(ProxyRequest.from(
                PROXY,
                HOST,
                "internal:8080",
                "X-Forwarded-For",
                "192.0.2.1, 203.0.113.9",
                "X-Forwarded-For",
                "10.0.0.3",
                "X-Forwarded-Proto",
                "https",
                "X-Forwarded-Host",
                "shop.example"));

        assertEquals("https|true|203.0.113.9:0|shop.example", view(seen));
    }

    @Test
    void aProxyThatAppendsToTheSchemeIsReadAtTheClientsPlace() {
        // The client sent "https" and "evil.example"; the edge 10.0.0.1 appended what it saw.
        assertEquals(
                "http|false|203.0.113.9:0|shop.example",
                view(xForwarded(ProxyRequest.from(
                        PROXY,
                        HOST,
                        "internal:8080",
                        "X-Forwarded-For",
                        "192.0.2.1, 203.0.113.9",
                        "X-Forwarded-Proto",
                        "https, http",
                        "X-Forwarded-Host",
                        "evil.example, shop.example"))));
        // Two trusted hops that both append: the edge wrote the value before the last.
        assertEquals(
                "https|true|203.0.113.9:0|shop.example",
                view(xForwarded(ProxyRequest.from(
                        PROXY,
                        HOST,
                        "internal:8080",
                        "X-Forwarded-For",
                        "203.0.113.9, 10.0.0.3",
                        "X-Forwarded-Proto",
                        "https, http",
                        "X-Forwarded-Host",
                        "shop.example, edge.internal"))));
    }

    @Test
    void xForwardedForReadsIpv6AndPorts() {
        assertEquals(
                "http|false|[2001:db8:0:0:0:0:0:17]:0|internal:8080",
                view(xForwarded(ProxyRequest.from(PROXY, HOST, "internal:8080", "X-Forwarded-For", "2001:db8::17"))));
        assertEquals(
                "http|false|203.0.113.9:51234|internal:8080",
                view(xForwarded(
                        ProxyRequest.from(PROXY, HOST, "internal:8080", "X-Forwarded-For", "203.0.113.9:51234"))));
        assertEquals(
                "http|false|10.0.0.1:40000|internal:8080",
                view(xForwarded(ProxyRequest.from(PROXY, HOST, "internal:8080", "X-Forwarded-For", "unknown"))));
    }

    // ---------------------------------------------------------------- the URI

    @Test
    void theUriOfTheRequestHasTheSchemeAndTheHostTheClientUsed() {
        assertEquals(
                "https://shop.example/path?a=1%2F2",
                forwarded(ProxyRequest.from(
                                PROXY,
                                HOST,
                                "internal:8080",
                                "Forwarded",
                                "for=203.0.113.9;proto=https;host=shop.example"))
                        .uri()
                        .toString());
        assertEquals(
                "https://shop.example:8443/path?a=1%2F2",
                xForwarded(ProxyRequest.from(
                                PROXY,
                                HOST,
                                "internal:8080",
                                "X-Forwarded-Proto",
                                "https",
                                "X-Forwarded-Host",
                                "shop.example",
                                "X-Forwarded-Port",
                                "8443"))
                        .uri()
                        .toString());
        // a scheme alone
        assertEquals(
                "https://internal:8080/path?a=1%2F2",
                forwarded(ProxyRequest.from(PROXY, HOST, "internal:8080", "Forwarded", "proto=https"))
                        .uri()
                        .toString());
    }

    @Test
    void theUriOfAClientIsTheOneReceived() {
        Request seen = forwarded(ProxyRequest.from(
                CLIENT, HOST, "internal:8080", "Forwarded", "for=192.0.2.1;proto=https;host=evil.example"));

        assertEquals("http://internal:8080/path?a=1%2F2", seen.uri().toString());
        // without a Host header there is no authority to replace
        assertEquals(
                "/path?a=1%2F2",
                forwarded(ProxyRequest.from(PROXY, "Forwarded", "proto=https"))
                        .uri()
                        .toString());
    }

    // ---------------------------------------------------------------- the handler

    @Test
    void theNextHandlerIsHandedTheView() throws Exception {
        ProxySettings settings = settings("forwarded");

        Response response = settings.apply(request -> Response.ok(view(request)))
                .handle(ProxyRequest.from(
                        PROXY, HOST, "internal:8080", "Forwarded", "for=203.0.113.9;proto=https;host=shop.example"));

        assertEquals(
                "https|true|203.0.113.9:0|shop.example",
                new String(response.body().asInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }

    private static Request forwarded(Request request) {
        return handler("forwarded").view(request);
    }

    private static Request xForwarded(Request request) {
        return handler("x-forwarded").view(request);
    }

    private static ForwardedRequests handler(String style) {
        return new ForwardedRequests(settings(style), request -> Response.ok("next"));
    }

    private static ProxySettings settings(String style) {
        return ProxySettings.read(
                        TestConfig.of(
                                Map.of("vidocq.http.proxy.trusted", "10.0.0.0/8", "vidocq.http.proxy.headers", style)),
                        "http.proxy.")
                .orElseThrow();
    }

    /** {@code scheme|secure|remote address:port|Host}. */
    private static String view(Request request) {
        var remote = request.remoteAddress();
        String address = remote.getAddress().getHostAddress();
        return request.scheme() + "|" + request.isSecure() + "|"
                + (address.contains(":") ? "[" + address + "]" : address) + ":" + remote.getPort() + "|"
                + request.header("Host").orElse(null);
    }

    private static List<String> names(Request request) {
        List<String> names = new java.util.ArrayList<>();
        request.headers().forEach(entry -> names.add(entry.name()));
        return names;
    }
}
