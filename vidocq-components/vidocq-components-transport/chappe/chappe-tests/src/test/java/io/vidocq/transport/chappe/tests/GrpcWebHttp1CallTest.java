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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.grpc.GrpcStatus;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A gRPC-Web call over HTTP/1.1 ends at its {@code grpc-timeout}, its handler sees it cancelled, and a request body that
 * cannot be read ends the call without an exception reaching the thread's uncaught-exception handler
 * (BUG-20270101-104, BUG-20270101-105).
 */
@Timeout(30)
class GrpcWebHttp1CallTest {

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    private int start(GrpcHandler handler) {
        server = Server.builder()
                .port(0)
                .handler(Router.builder()
                        .add(GrpcRoutes.grpcWeb("/svc/Wait", handler))
                        .build())
                .build();
        server.start();
        return server.port();
    }

    @Test
    void aHandlerThatWaitsWithoutSendingIsCancelledAtTheDeadlineOfTheCall() throws Exception {
        var sawCancel = new AtomicBoolean();
        var ended = new CountDownLatch(1);
        int port = start(call -> {
            try {
                for (int i = 0; i < 400 && !call.isCancelled(); i++) Thread.sleep(25); // NOSONAR java:S2925
                sawCancel.set(call.isCancelled());
            } finally {
                ended.countDown();
            }
        });
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(8_000);
            socket.getOutputStream()
                    .write(request(
                            "Content-Type: application/grpc-web",
                            "grpc-timeout: 300m",
                            "Content-Length: 0",
                            "Connection: close"));
            long start = System.nanoTime();
            String response = readToEof(socket);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            assertTrue(response.contains("grpc-status:" + GrpcStatus.DEADLINE_EXCEEDED), response);
            assertTrue(elapsedMs < 3_000, "the response ended at the deadline, not with the handler: " + elapsedMs);
        }
        assertTrue(ended.await(10, TimeUnit.SECONDS));
        assertTrue(sawCancel.get(), "the handler saw its call cancelled");
    }

    @Test
    void aBodyCutShortEndsTheCallWithoutAnUncaughtException() throws Exception {
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        var previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((_, e) -> uncaught.add(e));
        try {
            int port = start(_ -> {});
            try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                socket.setSoTimeout(8_000);
                socket.getOutputStream()
                        .write(request("Content-Type: application/grpc-web", "Content-Length: 100", "", "0123456789"));
                socket.shutdownOutput(); // the body ends at 10 of the 100 bytes
                readToEof(socket);
            }
            Thread.sleep(300); // NOSONAR java:S2925 - lets the producer thread end
            assertEquals(0, uncaught.size(), uncaught.toString());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    /** A POST to the route with {@code lines} after the Host header; an empty line ends the head, the rest is the body. */
    private static byte[] request(String... lines) {
        var text = new StringBuilder("POST /svc/Wait HTTP/1.1\r\nHost: localhost\r\n");
        boolean body = false;
        for (String line : lines) {
            if (line.isEmpty()) {
                text.append("\r\n");
                body = true;
            } else {
                text.append(line).append(body ? "" : "\r\n");
            }
        }
        if (!body) text.append("\r\n");
        return text.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String readToEof(Socket socket) throws IOException {
        var out = new ByteArrayOutputStream();
        var in = socket.getInputStream();
        byte[] buffer = new byte[4096];
        try {
            for (int n = in.read(buffer); n != -1; n = in.read(buffer)) out.write(buffer, 0, n);
        } catch (IOException _) {
            // a reset after what the server sent
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }
}
