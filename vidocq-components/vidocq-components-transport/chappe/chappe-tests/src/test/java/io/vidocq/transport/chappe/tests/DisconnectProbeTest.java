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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@code Request.onDisconnect} — best-effort client-disconnect probe for
 * long-suspended responses (plaintext HTTP/1.1).
 */
class DisconnectProbeTest {

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void callbackFiresWhenClientDisconnectsDuringSuspendedHandling() throws Exception {
        var disconnected = new CountDownLatch(1);
        var handlerArmed = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        server = Server.builder()
                .port(0)
                .handler(req -> {
                    armed.set(req.onDisconnect(disconnected::countDown));
                    handlerArmed.countDown();
                    // Suspended response: wait for the disconnect (or time out).
                    boolean fired = disconnected.await(5, TimeUnit.SECONDS);
                    return Response.ok(fired ? "DISCONNECTED" : "TIMEOUT");
                })
                .build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.getOutputStream().write("GET /wait HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertTrue(handlerArmed.await(5, TimeUnit.SECONDS), "the handler should have armed the probe");
        } // client gone (FIN)

        assertTrue(
                disconnected.await(3, TimeUnit.SECONDS), "the disconnect callback should fire after the client closes");
        assertTrue(armed.get(), "the probe should arm on a plaintext body-less request");
    }

    @Test
    void callbackDoesNotFireOnNormalCompletion() throws Exception {
        var fired = new AtomicBoolean();
        server = Server.builder()
                .port(0)
                .handler(req -> {
                    req.onDisconnect(() -> fired.set(true));
                    return Response.ok("OK");
                })
                .build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String resp = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(resp.contains("200"), resp);
        }
        // give a wrongly-lingering probe a chance to misfire
        Thread.sleep(300); // NOSONAR java:S2925 - a negative check needs time to misfire
        assertFalse(fired.get(), "no disconnect callback on a normally-completed request");
    }

    @Test
    void armingIsRefusedWhileTheRequestBodyIsPending() throws Exception {
        var armed = new AtomicBoolean(true);
        server = Server.builder()
                .port(0)
                .handler(req -> {
                    // Body present and not consumed: the probe must refuse to arm
                    // (it shares the parse buffer with the body reader).
                    armed.set(req.onDisconnect(() -> {}));
                    return Response.ok("OK");
                })
                .build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello"
                            .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String resp = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(resp.contains("200"), resp);
        }
        assertFalse(armed.get(), "onDisconnect must return false when a body is pending");
    }

    @Test
    void pipelinedBytesReadByTheProbeAreNotLost() throws Exception {
        var disconnected = new CountDownLatch(1);
        var handlerArmed = new CountDownLatch(1);
        server = Server.builder()
                .port(0)
                .handler(req -> {
                    if (req.path().startsWith("/wait")) {
                        req.onDisconnect(disconnected::countDown);
                        handlerArmed.countDown();
                        // Short suspension: long enough for the probe to poll (and
                        // swallow the pipelined bytes into the parse buffer).
                        try {
                            Thread.sleep(400); // NOSONAR java:S2925 - the probe must poll meanwhile
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return Response.ok("FIRST");
                    }
                    return Response.ok("SECOND");
                })
                .build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5000);
            var out = socket.getOutputStream();
            out.write("GET /wait HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertTrue(handlerArmed.await(5, TimeUnit.SECONDS), "the handler should have armed the probe");
            // Pipelined second request — the probe will read these bytes into
            // the parse buffer; they must be served after the first response.
            out.write(
                    "GET /second HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String all = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(all.contains("FIRST"), all);
            assertTrue(all.contains("SECOND"), "pipelined request lost by the probe: " + all);
            assertEquals(1, disconnected.getCount(), "no disconnect should have fired");
        }
    }

    /**
     * A release that waits for the body's producer (a servlet still running after a {@code HEAD} was answered)
     * arms the probe to learn that the client left (BUG-20261205-101).
     */
    @Test
    void aProbeArmedWhileTheResponseBodyIsReleasedFiresWhenTheClientLeaves() throws Exception {
        var disconnected = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        var fired = new CompletableFuture<Boolean>();
        server = Server.builder()
                .port(0)
                .handler(req -> Response.builder()
                        .status(StatusCode.OK)
                        .body(releasedWith(Body.of("ok"), () -> {
                            armed.set(req.onDisconnect(disconnected::countDown));
                            fired.complete(await(disconnected));
                        }))
                        .build())
                .build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("HEAD / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertTrue(readHead(socket).startsWith("HTTP/1.1 200"));
        } // client gone (FIN) while the release waits

        assertTrue(fired.get(10, TimeUnit.SECONDS), "the disconnect callback should fire during the release");
        assertTrue(armed.get(), "the probe should arm while the response body is released");
    }

    /**
     * A probe armed while the response body is released stops with the release: it never reads the connection
     * while the next request is parsed, and the next request may arm one of its own (BUG-20261205-101).
     */
    @Test
    void aProbeArmedWhileTheResponseBodyIsReleasedStopsWithTheRelease() throws Exception {
        var armedDuringRelease = new AtomicBoolean();
        var armedByTheNextRequest = new AtomicBoolean();
        server = Server.builder()
                .port(0)
                .handler(req -> {
                    if (req.path().equals("/first")) {
                        return Response.builder()
                                .status(StatusCode.OK)
                                .body(releasedWith(
                                        Body.of("FIRST"), () -> armedDuringRelease.set(req.onDisconnect(() -> {}))))
                                .build();
                    }
                    armedByTheNextRequest.set(req.onDisconnect(() -> {}));
                    return Response.ok("SECOND");
                })
                .build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5000);
            var out = socket.getOutputStream();
            out.write("GET /first HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.write(
                    "GET /second HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String all = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(all.contains("FIRST") && all.contains("SECOND"), all);
        }
        assertTrue(armedDuringRelease.get(), "the probe should arm while the response body is released");
        assertTrue(armedByTheNextRequest.get(), "the probe of the release should be stopped before the next request");
    }

    /**
     * A client that half-closes behind a pipelined request, while the response body is released, gets that request
     * served once the release returned, never before: it is parsed only then, so it never replaces the request a
     * producer may still read (BUG-20261205-101).
     */
    @Test
    void aProbeThatFiresWhileTheResponseBodyIsReleasedServesThePipelinedRequestAfterTheRelease() throws Exception {
        var disconnected = new CountDownLatch(1);
        var fired = new CompletableFuture<Boolean>();
        var released = new AtomicBoolean();
        var secondAfterRelease = new CompletableFuture<Boolean>();
        server = Server.builder()
                .port(0)
                .handler(req -> {
                    if (req.path().equals("/first")) {
                        return Response.builder()
                                .status(StatusCode.OK)
                                .body(releasedWith(Body.of("FIRST"), () -> {
                                    req.onDisconnect(disconnected::countDown);
                                    fired.complete(await(disconnected));
                                    released.set(true);
                                }))
                                .build();
                    }
                    secondAfterRelease.complete(released.get());
                    return Response.ok("SECOND");
                })
                .build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            var out = socket.getOutputStream();
            out.write("HEAD /first HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.write("GET /second HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            socket.shutdownOutput(); // the client leaves behind its pipelined request
            String all = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(fired.get(10, TimeUnit.SECONDS), "the disconnect callback should fire during the release");
            assertTrue(all.contains("SECOND"), all);
        }
        assertTrue(secondAfterRelease.get(10, TimeUnit.SECONDS), "the pipelined request is parsed after the release");
    }

    /** {@code body}, whose release runs {@code onRelease} first. */
    private static Body releasedWith(Body body, Runnable onRelease) {
        return new Body() {
            @Override
            public long contentLength() {
                return body.contentLength();
            }

            @Override
            public InputStream asInputStream() {
                return body.asInputStream();
            }

            @Override
            public Flow.Publisher<ByteBuffer> asPublisher() {
                return body.asPublisher();
            }

            @Override
            public void release() {
                onRelease.run();
                body.release();
            }
        };
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String readHead(Socket socket) throws IOException {
        var head = new StringBuilder();
        var in = socket.getInputStream();
        int c;
        while ((c = in.read()) != -1) {
            head.append((char) c);
            if (head.toString().endsWith("\r\n\r\n")) break;
        }
        return head.toString();
    }
}
