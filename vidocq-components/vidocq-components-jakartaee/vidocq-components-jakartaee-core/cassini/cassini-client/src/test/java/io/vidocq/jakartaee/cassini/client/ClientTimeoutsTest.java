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
package io.vidocq.jakartaee.cassini.client;

import io.vidocq.jakartaee.cassini.client.support.FakeHttpServer;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client bounds the wait for the response headers, the silence within a response body (except on an event stream)
 * and, when it is asked to, the whole call. The connect timeout, the headers timeout and the silence of the body each
 * have a default, and 0 switches a bound off.
 */
class ClientTimeoutsTest {

    private static final String HEADERS = "io.vidocq.cassini.client.headersTimeout";
    private static final String BODY_IDLE = "io.vidocq.cassini.client.bodyIdleTimeout";
    private static final String CALL = "io.vidocq.cassini.client.callTimeout";

    private static void pause(CountDownLatch release, long seconds) {
        try {
            release.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** Sends the headers, one piece, then waits on {@code release} before it ends the body. */
    private static FakeHttpServer stallingBody(String contentType, CountDownLatch release) throws Exception {
        return new FakeHttpServer(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            out.write("first piece".getBytes(StandardCharsets.UTF_8));
            out.flush();
            pause(release, 10);
            out.close();
        });
    }

    @Test
    void aServerThatSendsNoHeadersFailsTheCallAtTheHeadersTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                pause(release, 10);
                FakeHttpServer.respond(exchange, 200, "late");
             });
             Client client = ClientBuilder.newBuilder().property(HEADERS, 300).build()) {
            var request = client.target(server.baseUrl()).request();

            ProcessingException failure = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(ProcessingException.class, request::get));

            assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aServerThatFallsSilentInTheBodyFailsTheCallAtTheBodyTimeoutWhateverTheReadTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (FakeHttpServer server = stallingBody("text/plain", release);
             Client client = ClientBuilder.newBuilder().property(BODY_IDLE, 300).build()) {
            var request = client.target(server.baseUrl()).request();

            ProcessingException failure = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(ProcessingException.class, request::get));

            assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aStalledEventStreamIsNotCutAtTheBodyTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                out.write("data: one\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                pause(release, 2);
                out.write("data: two\n\n".getBytes(StandardCharsets.UTF_8));
                out.close();
             });
             Client client = ClientBuilder.newBuilder().property(BODY_IDLE, 300).build()) {
            Response response = client.target(server.baseUrl()).request().get();

            assertEquals("data: one\n\ndata: two\n\n", response.readEntity(String.class));
        } finally {
            release.countDown();
        }
    }

    @Test
    void aZeroBodyTimeoutLetsASilentBodyWait() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                out.write("a".getBytes(StandardCharsets.UTF_8));
                out.flush();
                java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(700).toNanos());
                out.write("b".getBytes(StandardCharsets.UTF_8));
                out.close();
             });
             Client client = ClientBuilder.newBuilder().property(BODY_IDLE, 0).readTimeout(200, TimeUnit.MILLISECONDS)
                     .build()) {
            Response response = client.target(server.baseUrl()).request().get();

            assertEquals("ab", response.readEntity(String.class));
        }
    }

    @Test
    void theCallDeadlineEndsABodyThatKeepsComing() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int i = 0; i < 100; i++) {
                        out.write("piece".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
                    }
                } catch (java.io.IOException _) {
                    // the client went away
                }
             });
             Client client = ClientBuilder.newBuilder().property(CALL, 400).build()) {
            var request = client.target(server.baseUrl()).request();

            ProcessingException failure = assertTimeoutPreemptively(Duration.ofSeconds(4),
                    () -> assertThrows(ProcessingException.class, request::get));

            assertInstanceOf(HttpTimeoutException.class, failure.getCause());
            assertTrue(String.valueOf(failure.getCause().getMessage()).contains("400"), failure.getCause().getMessage());
        }
    }

    @Test
    void theCallDeadlineEndsAServerThatSendsNoHeaders() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                pause(release, 10);
                FakeHttpServer.respond(exchange, 200, "late");
             });
             Client client = ClientBuilder.newBuilder().property(CALL, 300).build()) {
            var request = client.target(server.baseUrl()).request();

            ProcessingException failure = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(ProcessingException.class, request::get));

            assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aCallThatEndsBeforeTheDeadlineIsServed() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> FakeHttpServer.respond(exchange, 200, "ok"));
             Client client = ClientBuilder.newBuilder().property(CALL, 5_000).build()) {
            assertEquals("ok", client.target(server.baseUrl()).request().get().readEntity(String.class));
        }
    }
}
