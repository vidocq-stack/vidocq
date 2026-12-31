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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.transport.chappe.api.settings.ServerSettings;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;

import org.junit.jupiter.api.Test;

/**
 * What a listener that trusts proxies logs of a forwarding header it cannot read: at DEBUG, and the request is served
 * as the connection says. Read through the public settings, {@code http.proxy.trusted} and {@code http.proxy.headers}.
 */
class ForwardedRequestsLogTest {

    private static final String LOGGER = "io.vidocq.transport.chappe.api.settings.ForwardedRequests";
    private static final String PROXY = "10.0.0.1";
    private static final String HOST = "Host";

    @Test
    void aClientThatIsNoAddressIsLoggedAtDebugAndNeverFails() {
        int before = CapturingLoggerFinder.RECORDS.size();
        Request seen = forwarded(
                ProxyRequest.from(PROXY, HOST, "internal:8080", "Forwarded", "for=client.example;proto=https"));

        assertEquals("https|true|10.0.0.1:40000|internal:8080", view(seen));
        assertEquals(
                List.of("A trusted proxy named a client that is no address: the remote address is the last"
                        + " hop that has one, 10.0.0.1"),
                debugSince(before));
    }

    @Test
    void aSchemeOrAHostThatIsNoneIsLeftOutWithADebugLog() {
        int before = CapturingLoggerFinder.RECORDS.size();
        Request seen = forwarded(ProxyRequest.from(
                PROXY, HOST, "internal:8080", "Forwarded", "for=203.0.113.9;proto=gopher;host=\"evil.example/path\""));

        assertEquals("http|false|203.0.113.9:0|internal:8080", view(seen));
        assertEquals(
                List.of(
                        "Forwarded: the scheme is neither http nor https, the scheme of the connection is" + " kept",
                        "Forwarded: the host is not a host name or an address with an optional port, the Host header is"
                                + " kept"),
                debugSince(before));
    }

    @Test
    void aPortThatIsNoneIsLeftOutWithADebugLog() {
        int before = CapturingLoggerFinder.RECORDS.size();
        for (String port : List.of("0", "65536", "443x", "-1", "123456")) {
            Request seen = xForwarded(ProxyRequest.from(
                    PROXY, HOST, "internal:8080", "X-Forwarded-Proto", "wss", "X-Forwarded-Port", port));

            assertEquals("https|true|10.0.0.1:40000|internal:8080", view(seen), port);
        }
        assertEquals(5, debugSince(before).size(), debugSince(before).toString());
        assertTrue(debugSince(before).getFirst().startsWith("X-Forwarded: the port is not a port"));
    }

    /**
     * The messages the handler logged at DEBUG since the record {@code before}. Read from a snapshot of the list:
     * every test of this JVM logs into it, and a view of it ({@code subList}) fails on a line that arrives late.
     */
    private static List<String> debugSince(int before) {
        return CapturingLoggerFinder.RECORDS.stream()
                .skip(before)
                .filter(entry -> LOGGER.equals(entry.logger()) && entry.level() == System.Logger.Level.DEBUG)
                .map(CapturingLoggerFinder.Entry::message)
                .toList();
    }

    private static Request forwarded(Request request) {
        return seenThrough("forwarded", request);
    }

    private static Request xForwarded(Request request) {
        return seenThrough("x-forwarded", request);
    }

    /** {@code request}, as the handler behind the trusted proxies of the settings sees it. */
    private static Request seenThrough(String style, Request request) {
        AtomicReference<Request> seen = new AtomicReference<>();
        Handler behindProxies = ServerSettings.read(
                        ChappeSettings.of(Map.of("http.proxy.trusted", "10.0.0.0/8", "http.proxy.headers", style)))
                .proxies("default")
                .orElseThrow()
                .apply(served -> {
                    seen.set(served);
                    return Response.ok("next");
                });
        try {
            behindProxies.handle(request);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return seen.get();
    }

    /** {@code scheme|secure|remote address:port|Host}. */
    private static String view(Request request) {
        var remote = request.remoteAddress();
        String address = remote.getAddress().getHostAddress();
        return request.scheme() + "|" + request.isSecure() + "|"
                + (address.contains(":") ? "[" + address + "]" : address) + ":" + remote.getPort() + "|"
                + request.header("Host").orElse(null);
    }
}
