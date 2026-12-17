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
package io.vidocq.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.Server;
import io.vidocq.chappe.api.settings.ChappeSettings;
import io.vidocq.chappe.api.settings.Listeners;
import io.vidocq.chappe.api.settings.ServerSettings;

import org.junit.jupiter.api.Test;

/**
 * {@code ServerSettings.listen}: an application that uses Chappe alone starts one server per listener of its
 * {@link ChappeSettings}, on real sockets.
 */
class SettingsListenersTest {

    private static final Handler HELLO = request -> Response.ok(
            request.scheme() + " " + request.remoteAddress().getAddress().getHostAddress());

    @Test
    void eachListenerOfTheSettingsServesTheHandler() throws Exception {
        ChappeSettings settings = ChappeSettings.of(Map.of(
                "listeners",
                "default,admin",
                "http.host",
                "127.0.0.1",
                "http.port",
                "0",
                "listener.admin.host",
                "127.0.0.1",
                "listener.admin.port",
                "0"));

        try (Listeners listeners = ServerSettings.read(settings).listen(HELLO)) {
            assertEquals(List.of("default", "admin"), listeners.names());
            assertFalse(listeners.server("default").orElseThrow().isRunning(), "not started yet");
            listeners.start();

            for (String name : listeners.names()) {
                Server server = listeners.server(name).orElseThrow();
                assertEquals("http 127.0.0.1", get(server, Map.of()), name);
            }
            assertTrue(listeners.server("https").isEmpty(), "no key material, no HTTPS listener");
            Server admin = listeners.server("admin").orElseThrow();
            listeners.stop();
            assertFalse(admin.isRunning());
        }
    }

    /** {@code http.proxy.trusted}: the handler sees the request as its client sent it to the proxy. */
    @Test
    void aListenerSeesARequestAsItsTrustedProxiesForwardedIt() throws Exception {
        Map<String, String> values =
                new HashMap<>(Map.of("http.host", "127.0.0.1", "http.port", "0", "http.max-connections", "50"));
        Map<String, String> forwarded = Map.of("Forwarded", "for=203.0.113.9;proto=https");

        try (Listeners untrusting =
                ServerSettings.read(ChappeSettings.of(values)).listen(HELLO)) {
            untrusting.start();
            Server server = untrusting.server("default").orElseThrow();
            assertEquals("http 127.0.0.1", get(server, forwarded), "nobody is trusted: the header is not read");
            assertEquals(50, server.config().maxConnections());
        }

        values.put("http.proxy.trusted", "127.0.0.1");
        try (Listeners trusting = ServerSettings.read(ChappeSettings.of(values)).listen(HELLO)) {
            trusting.start();
            assertEquals("https 203.0.113.9", get(trusting.server("default").orElseThrow(), forwarded));
        }
    }

    private static String get(Server server, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/"))
                .timeout(Duration.ofSeconds(5));
        headers.forEach(request::header);
        try (HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpResponse<String> response = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            return response.body();
        }
    }
}
