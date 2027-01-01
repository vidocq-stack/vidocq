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
 * The client reads a response body with a bound on its size, {@code io.vidocq.cassini.client.maxEntitySize}, and a
 * read timeout that also bounds the silence of a server while the body comes: it read every body whole with no bound,
 * and a {@code readTimeout} stopped once the headers arrived, so a server that sent them and then fell silent held
 * the call forever (vidocq-security-scans#136, scan finding {@code 20261203-F11}).
 */
class ResponseBoundsTest {

    private static final String MAX = "io.vidocq.cassini.client.maxEntitySize";

    @Test
    void aBodyAtTheBoundIsRead() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> FakeHttpServer.respond(exchange, 200, "x".repeat(1024)));
             Client client = ClientBuilder.newBuilder().property(MAX, 1024).build()) {
            Response response = client.target(server.baseUrl()).request().get();

            assertEquals(1024, response.readEntity(String.class).length());
        }
    }

    @Test
    void aBodyPastTheBoundFailsTheCall() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> FakeHttpServer.respond(exchange, 200, "x".repeat(1025)));
             Client client = ClientBuilder.newBuilder().property(MAX, 1024).build()) {
            var request = client.target(server.baseUrl()).request();

            ProcessingException failure = assertThrows(ProcessingException.class, request::get);

            assertTrue(String.valueOf(failure.getCause()).contains("1024"), String.valueOf(failure.getCause()));
        }
    }

    @Test
    void aBodyOfUnknownLengthPastTheBoundFailsTheCall() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int i = 0; i < 8; i++) out.write(new byte[512]);
                }
             });
             Client client = ClientBuilder.newBuilder().property(MAX, 1024).build()) {
            var request = client.target(server.baseUrl()).request();

            assertThrows(ProcessingException.class, request::get);
        }
    }

    /** A decompressing response filter: the stream it sets holds more than the bytes that came over the wire. */
    private static final jakarta.ws.rs.client.ClientResponseFilter INFLATING =
            (request, response) -> response.setEntityStream(new java.io.ByteArrayInputStream(new byte[4096]));

    @Test
    void aStreamAResponseFilterSetPastTheBoundFailsTheCall() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> FakeHttpServer.respond(exchange, 200, "small"));
             Client client = ClientBuilder.newBuilder().property(MAX, 1024).register(INFLATING).build()) {
            var request = client.target(server.baseUrl()).request();

            ProcessingException failure = assertThrows(ProcessingException.class, () -> bodyOf(request));

            assertTrue(String.valueOf(failure.getMessage()).contains("1024")
                    || String.valueOf(failure.getCause()).contains("1024"), String.valueOf(failure));
        }
    }

    private static String bodyOf(jakarta.ws.rs.client.Invocation.Builder request) {
        return request.get().readEntity(String.class);
    }

    @Test
    void aStreamAResponseFilterSetWithinTheBoundIsRead() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> FakeHttpServer.respond(exchange, 200, "small"));
             Client client = ClientBuilder.newBuilder().property(MAX, 4096).register(INFLATING).build()) {
            Response response = client.target(server.baseUrl()).request().get();

            assertEquals(4096, response.readEntity(byte[].class).length);
        }
    }

    @Test
    void aServerThatFallsSilentInTheBodyTimesOut() throws Exception {
        CountDownLatch end = new CountDownLatch(1);
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                out.write("first piece".getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    end.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                out.close();
             });
             Client client = ClientBuilder.newBuilder().readTimeout(300, TimeUnit.MILLISECONDS).build()) {
            var request = client.target(server.baseUrl()).request();

            ProcessingException failure = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(ProcessingException.class, request::get));

            assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        } finally {
            end.countDown();
        }
    }

    @Test
    void aBodyThatKeepsComingOutlivesTheReadTimeout() throws Exception {
        try (FakeHttpServer server = new FakeHttpServer(exchange -> {
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int i = 0; i < 6; i++) {
                        out.write("piece".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
                    }
                }
             });
             Client client = ClientBuilder.newBuilder().readTimeout(300, TimeUnit.MILLISECONDS).build()) {
            Response response = client.target(server.baseUrl()).request().get();

            assertEquals("piece".repeat(6), response.readEntity(String.class));
        }
    }
}
