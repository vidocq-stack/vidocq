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
package io.vidocq.microprofile.cyrano.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A client with a timeout set, and a server that says nothing, or too little, for too long. */
@Timeout(30)
class CyranoTimeoutsEndToEndTest {

    @Path("/")
    public interface Remote {
        @GET
        @Path("silent")
        String silent();

        @GET
        @Path("stalled")
        String stalled();

        @GET
        @Path("dripping")
        String dripping();
    }

    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private URI base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/silent", exchange -> await());
        server.createContext("/stalled", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("begin".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            await();
        });
        server.createContext("/dripping", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                for (int i = 0; i < 100 && !release.await(50, TimeUnit.MILLISECONDS); i++) {
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                }
            } catch (IOException | InterruptedException _) {
                // the client gave up
            }
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void await() {
        try {
            release.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    @AfterEach
    void stop() {
        release.countDown();
        threads.shutdownNow();
        server.stop(0);
    }

    private Remote client(String property, long ms) {
        return new CyranoRestClientBuilder().baseUri(base).property(property, ms).build(Remote.class);
    }

    @Test
    void aServerThatSendsNoHeadersFailsTheCallAtTheHeadersTimeout() {
        Remote client = client(CyranoTimeouts.HEADERS_TIMEOUT_PROPERTY, 300);

        ProcessingException failure = assertThrows(ProcessingException.class, client::silent);

        HttpTimeoutException cause = assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        assertTrue(cause.getMessage().contains("300"), cause.getMessage());
    }

    @Test
    void aBodyThatStopsFailsTheCallAtTheBodyIdleTimeout() {
        Remote client = client(CyranoTimeouts.BODY_IDLE_TIMEOUT_PROPERTY, 300);

        ProcessingException failure = assertThrows(ProcessingException.class, client::stalled);

        assertInstanceOf(HttpTimeoutException.class, failure.getCause());
    }

    @Test
    void aBodyThatKeepsComingIsCutAtTheCallTimeout() {
        Remote client = client(CyranoTimeouts.CALL_TIMEOUT_PROPERTY, 500);

        ProcessingException failure = assertThrows(ProcessingException.class, client::dripping);

        HttpTimeoutException cause = assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        assertEquals("The call did not end within 500 ms", cause.getMessage());
    }
}
