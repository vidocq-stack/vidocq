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
package io.vidocq.chappe.api.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.vidocq.chappe.api.GrpcDispatch;
import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.Headers;
import io.vidocq.chappe.api.Request;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.StatusCode;
import io.vidocq.chappe.api.Takeover;

import org.junit.jupiter.api.Test;

/** The keys of {@code vidocq.https.hsts.*}, and the header the listener adds, without sockets. */
class HstsTest {

    private static final String PREFIX = "vidocq.https.hsts.";
    /** The prefix Chappe reads, which the settings of the tests write as {@link #PREFIX}. */
    private static final String READ = "https.hsts.";
    /** A request of a TLS listener. */
    private static final ProxyRequest OVER_TLS = ProxyRequest.of("127.0.0.1", true);

    @Test
    void noMaxAgeNoHeader() {
        assertEquals(Optional.empty(), read(Map.of()));
    }

    @Test
    void theMaxAgeIsAnIsoDurationSentInSeconds() {
        assertEquals("max-age=31536000", header(Map.of(PREFIX + "max-age", "P365D")));
        assertEquals("max-age=3600", header(Map.of(PREFIX + "max-age", " PT1H ")));
        // max-age=0 tells a browser to forget the host: how HSTS is undone
        assertEquals("max-age=0", header(Map.of(PREFIX + "max-age", "PT0S")));
    }

    @Test
    void includeSubDomainsAndPreloadAreAppended() {
        assertEquals(
                "max-age=31536000; includeSubDomains",
                header(Map.of(PREFIX + "max-age", "P365D", PREFIX + "include-sub-domains", "true")));
        assertEquals(
                "max-age=63072000; includeSubDomains; preload",
                header(Map.of(
                        PREFIX + "max-age",
                        "P730D",
                        PREFIX + "include-sub-domains",
                        "TRUE",
                        PREFIX + "preload",
                        "true")));
        assertEquals(
                "max-age=600",
                header(Map.of(
                        PREFIX + "max-age",
                        "PT10M",
                        PREFIX + "include-sub-domains",
                        "false",
                        PREFIX + "preload",
                        "false")));
    }

    @Test
    void aMaxAgeThatIsNotADurationFailsNamingTheKey() {
        for (String value : List.of("365d", "forever", "-P1D")) {
            Map<String, String> config = Map.of(PREFIX + "max-age", value);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> read(config), value);
            assertTrue(e.getMessage().startsWith(PREFIX + "max-age "), e.getMessage());
            assertTrue(e.getMessage().contains("P365D"), e.getMessage());
        }
    }

    @Test
    void aFlagThatIsNotABooleanFailsNamingTheKey() {
        Map<String, String> config = Map.of(PREFIX + "max-age", "P365D", PREFIX + "include-sub-domains", "yes please");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> read(config));
        assertTrue(
                e.getMessage().contains(PREFIX + "include-sub-domains is true or false, got 'yes please'"),
                e.getMessage());
    }

    @Test
    void aFlagWithoutMaxAgeFailsTheStart() {
        Map<String, String> config = Map.of(PREFIX + "include-sub-domains", "true");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> read(config));
        assertTrue(
                e.getMessage().contains(PREFIX + "include-sub-domains set, but no " + PREFIX + "max-age"),
                e.getMessage());
    }

    @Test
    void preloadNeedsIncludeSubDomains() {
        Map<String, String> config = Map.of(PREFIX + "max-age", "P365D", PREFIX + "preload", "true");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> read(config));
        assertTrue(
                e.getMessage().contains(PREFIX + "preload needs " + PREFIX + "include-sub-domains=true"),
                e.getMessage());
    }

    @Test
    void preloadNeedsAMaxAgeOfAtLeastOneYear() {
        Map<String, String> config =
                Map.of(PREFIX + "max-age", "P364D", PREFIX + "include-sub-domains", "true", PREFIX + "preload", "true");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> read(config));
        assertTrue(
                e.getMessage().contains(PREFIX + "preload needs a " + PREFIX + "max-age of at least one year"),
                e.getMessage());
    }

    @Test
    void anUnknownKeyFailsTheStart() {
        Map<String, String> config = Map.of(PREFIX + "max-age", "P365D", PREFIX + "maxage", "P1D");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> read(config));
        assertTrue(e.getMessage().startsWith(PREFIX + "maxage is not a key of HSTS"), e.getMessage());
    }

    @Test
    void theHeaderIsAddedToAResponseThatHasNone() throws Exception {
        Response response = Response.builder()
                .status(io.vidocq.chappe.api.StatusCode.OK)
                .header("Content-Type", "text/plain")
                .trailer("x-check", "1")
                .body("hi")
                .build();
        Response wrapped = hsts().apply(request -> response).handle(OVER_TLS);

        assertEquals(List.of("max-age=31536000"), wrapped.headers().all("Strict-Transport-Security"));
        assertEquals(Optional.of("text/plain"), wrapped.headers().first("Content-Type"));
        assertSame(response.body(), wrapped.body());
        assertEquals(response.status(), wrapped.status());
        assertEquals(Optional.of("1"), wrapped.trailers().first("x-check"));
    }

    @Test
    void aHeaderTheApplicationSetIsKept() throws Exception {
        Response response = Response.builder()
                .status(io.vidocq.chappe.api.StatusCode.OK)
                .header("strict-transport-security", "max-age=5")
                .build();

        assertSame(response, hsts().apply(request -> response).handle(OVER_TLS));
    }

    @Test
    void aDispatchIsHandedOverAsIs() throws Exception {
        Response grpc = new GrpcDispatch(call -> {});
        Handler next = (Request request) -> grpc;

        assertSame(grpc, hsts().apply(next).handle(OVER_TLS));
    }

    @Test
    void aTakeoverOfAnyProtocolIsHandedOverAsIs() throws Exception {
        Response takeover = new Takeover() {
            @Override
            public StatusCode status() {
                return StatusCode.OK;
            }

            @Override
            public Headers headers() {
                return Headers.empty();
            }

            @Override
            public Takeover withHeaders(Headers headers) {
                return this;
            }
        };
        Handler next = (Request request) -> takeover;

        assertSame(takeover, hsts().apply(next).handle(OVER_TLS));
    }

    @Test
    void aRequestATrustedProxyForwardedAsHttpGetsNoHeader() throws Exception {
        Response response = Response.ok("hi");
        Request forwardedAsHttp =
                new ProxiedRequest(OVER_TLS, OVER_TLS.remoteAddress(), "http", OVER_TLS.headers(), true);

        assertSame(response, hsts().apply(request -> response).handle(forwardedAsHttp));
    }

    private static Hsts hsts() {
        return Hsts.read(TestConfig.of(Map.of(PREFIX + "max-age", "P365D")), READ)
                .orElseThrow();
    }

    private static String header(Map<String, String> config) {
        return read(config).orElseThrow().header();
    }

    private static Optional<Hsts> read(Map<String, String> config) {
        return Hsts.read(TestConfig.of(config), READ);
    }
}
