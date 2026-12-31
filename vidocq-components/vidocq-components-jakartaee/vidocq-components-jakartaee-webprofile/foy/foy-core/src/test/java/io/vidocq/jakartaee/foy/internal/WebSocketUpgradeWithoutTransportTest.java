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
package io.vidocq.jakartaee.foy.internal;

import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.bridge.ChappeServletBridge;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.dispatcher.FilterRegistry;
import io.vidocq.jakartaee.foy.internal.dispatcher.ServletDispatcher;
import io.vidocq.jakartaee.foy.internal.dispatcher.UrlPatternMatcher;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketListener;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketUpgradeHandler;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A deployment that was given no {@code WebSocketTransport}: foy-core alone speaks HTTP only. */
class WebSocketUpgradeWithoutTransportTest {

    private static final AtomicInteger DESTROYED = new AtomicInteger();

    public static final class Handler implements WebSocketUpgradeHandler {
        @Override
        public String subprotocol() {
            return null;
        }

        @Override
        public WebSocketListener listener() {
            throw new AssertionError("the connection never opens");
        }

        @Override
        public void destroy() {
            DESTROYED.incrementAndGet();
        }
    }

    @Test
    void theUpgradeIsAnsweredWithA500AndTheHandlerIsDestroyed() throws Exception {
        var context = TestSecurity.permitAll(new VidocqServletContext("/"));
        var servlet = new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
                req.upgrade(Handler.class);
            }
        };
        var bridge = new ChappeServletBridge(new ServletDispatcher(
                List.of(new ServletDispatcher.Mapping(UrlPatternMatcher.of("/ws"), servlet, "WS"))),
                new FilterRegistry(List.of()), context, "/");
        var started = TestServerLauncher.start(bridge);
        DESTROYED.set(0);
        try (var log = LogCapture.of(ChappeServletBridge.class.getName()); var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + started.port + "/ws")).build();
            assertEquals(500, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(1, log.warnings().size(), "one line says why");
        } finally {
            started.server.stop();
        }
        assertEquals(1, DESTROYED.get());
    }

    @Test
    void theDefaultOptionsHaveNone() {
        assertNull(DeployOptions.defaults(getClass().getClassLoader()).webSockets());
    }
}
