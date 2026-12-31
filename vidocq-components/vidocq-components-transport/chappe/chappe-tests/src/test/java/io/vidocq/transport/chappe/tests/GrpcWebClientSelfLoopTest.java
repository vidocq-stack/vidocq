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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.grpc.client.GrpcWebClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Self-loop: a Chappe server with a {@code grpcWeb} endpoint ↔ the
 * {@link GrpcWebClient} client (based on the JDK's {@link java.net.http.HttpClient}).
 * <p>
 * Validates that the gRPC-Web wire protocol works in both directions with two
 * independent implementations on the Chappe side (low-level transport vs high-level client API).
 */
class GrpcWebClientSelfLoopTest {

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void binaryUnaryEcho() throws Exception {
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/echo.EchoService/Echo", call -> {
                    byte[] req = call.receive();
                    call.send(req);
                    call.complete(GrpcStatus.OK, "");
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();

        var client = GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + server.port()))
                .httpClient(http1Client())
                .build();
        var resp = client.unary("/echo.EchoService/Echo", "hello".getBytes(StandardCharsets.UTF_8));

        assertTrue(resp.isOk(), "expected OK, got status=" + resp.status() + " msg=" + resp.message());
        assertTrue(resp.firstMessage().isPresent());
        assertArrayEquals(
                "hello".getBytes(StandardCharsets.UTF_8), resp.firstMessage().orElseThrow());
    }

    @Test
    void textUnaryEcho() throws Exception {
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/svc/Echo", call -> {
                    byte[] req = call.receive();
                    call.send(req);
                    call.complete(GrpcStatus.OK, "");
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();

        var client = GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + server.port()))
                .mode(GrpcWebClient.Mode.TEXT)
                .httpClient(http1Client())
                .build();
        var resp = client.unary("/svc/Echo", "bonjour".getBytes(StandardCharsets.UTF_8));

        assertTrue(resp.isOk());
        assertArrayEquals(
                "bonjour".getBytes(StandardCharsets.UTF_8), resp.firstMessage().orElseThrow());
    }

    @Test
    void serverStreamingCollectsAllMessages() throws Exception {
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/svc/Stream", call -> {
                    call.receive();
                    for (int i = 0; i < 4; i++) {
                        call.send(("chunk-" + i).getBytes(StandardCharsets.UTF_8));
                    }
                    call.complete(GrpcStatus.OK, "");
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();

        var client = GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + server.port()))
                .httpClient(http1Client())
                .build();
        var resp = client.serverStream("/svc/Stream", new byte[] {0});

        assertTrue(resp.isOk());
        assertEquals(4, resp.messages().size());
        for (int i = 0; i < 4; i++) {
            assertArrayEquals(
                    ("chunk-" + i).getBytes(StandardCharsets.UTF_8),
                    resp.messages().get(i));
        }
    }

    @Test
    void handlerErrorPropagatesStatusAndMessage() throws Exception {
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/svc/Boom", call -> {
                    call.receive();
                    call.complete(GrpcStatus.PERMISSION_DENIED, "nope");
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();

        var client = GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + server.port()))
                .httpClient(http1Client())
                .build();
        var resp = client.unary("/svc/Boom", new byte[] {1});

        assertEquals(GrpcWebClient.Status.PERMISSION_DENIED, resp.status());
        assertEquals("nope", resp.message());
        assertEquals(0, resp.messages().size(), "aucun message en cas d'erreur immédiate");
    }

    @ParameterizedTest
    @EnumSource(GrpcWebClient.Mode.class)
    void aResponseBodyOverTheLimitEndsTheCallWithResourceExhausted(GrpcWebClient.Mode mode) throws Exception {
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/svc/Big", call -> {
                    call.receive();
                    call.send(new byte[2 * 1024 * 1024]);
                    call.complete(GrpcStatus.OK, "");
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();

        var client = GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + server.port()))
                .mode(mode)
                .maxResponseSize(1024 * 1024)
                .httpClient(http1Client())
                .build();
        var resp = client.unary("/svc/Big", new byte[] {1});

        assertEquals(GrpcWebClient.Status.RESOURCE_EXHAUSTED, resp.status(), String.valueOf(resp.message()));
        assertTrue(resp.message().contains("1048576"), resp.message());
        assertEquals(0, resp.messages().size());
    }

    @ParameterizedTest
    @EnumSource(GrpcWebClient.Mode.class)
    void aResponseBodyWithinTheLimitIsRead(GrpcWebClient.Mode mode) throws Exception {
        byte[] message = new byte[512 * 1024];
        message[message.length - 1] = 7;
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/svc/Big", call -> {
                    call.receive();
                    call.send(message);
                    call.complete(GrpcStatus.OK, "");
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();

        var client = GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + server.port()))
                .mode(mode)
                .maxResponseSize(1024 * 1024)
                .httpClient(http1Client())
                .build();
        var resp = client.unary("/svc/Big", new byte[] {1});

        assertTrue(resp.isOk(), "status=" + resp.status() + " msg=" + resp.message());
        assertArrayEquals(message, resp.firstMessage().orElseThrow());
    }

    @Test
    void aTextResponseOfSeveralPaddedChunksIsRead() throws Exception {
        // Framed, 512 KiB + 5 bytes: the server encodes the message and the trailers apart, each with its padding.
        byte[] message = new byte[512 * 1024];
        message[message.length - 1] = 9;
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/svc/Big", call -> {
                    call.receive();
                    call.send(message);
                    call.send(new byte[] {1});
                    call.complete(GrpcStatus.OK, "");
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();

        var client = GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + server.port()))
                .mode(GrpcWebClient.Mode.TEXT)
                .httpClient(http1Client())
                .build();
        var resp = client.serverStream("/svc/Big", new byte[] {1});

        assertTrue(resp.isOk(), "status=" + resp.status() + " msg=" + resp.message());
        assertEquals(2, resp.messages().size());
        assertArrayEquals(message, resp.messages().get(0));
        assertArrayEquals(new byte[] {1}, resp.messages().get(1));
    }

    @Test
    void theMaximumResponseSizeMustBePositive() {
        var builder = GrpcWebClient.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.maxResponseSize(0));
        assertThrows(IllegalArgumentException.class, () -> builder.maxResponseSize(-1));
    }

    /**
     * Chappe supports cleartext HTTP/2 only via prior knowledge (direct PRI preface),
     * not via HTTP/1.1 {@code h2c} Upgrade. However, the JDK {@code HttpClient} on cleartext
     * {@code http://} attempts upgrade rather than prior knowledge — the connection therefore
     * ends up on HTTP/1.1. gRPC-Web works perfectly well over HTTP/1.1 (trailers are already
     * inline in the body), so HTTP/1.1 is explicitly forced for cleartext self-loop
     * tests.
     */
    private static HttpClient http1Client() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }
}
