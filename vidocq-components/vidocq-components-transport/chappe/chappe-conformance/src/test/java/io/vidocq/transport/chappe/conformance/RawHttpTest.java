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
package io.vidocq.transport.chappe.conformance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/**
 * A response that does not end within the client timeout fails with what arrived and a thread
 * dump, instead of an empty response that a test then reports as "no response".
 */
class RawHttpTest {

    @Test
    void aResponseThatEndsIsReturnedWhole() throws Exception {
        try (var peer = new Peer("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n", true)) {
            assertEquals(
                    "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n",
                    RawHttp.sendAndReceive(peer.port(), "GET / HTTP/1.1\r\n\r\n", 1_000));
        }
    }

    @Test
    void aTimeoutFailsWithTheBytesReceivedAndAThreadDump() throws Exception {
        try (var peer = new Peer("HTTP/1.1 400 Bad", false)) {
            int port = peer.port();
            AssertionError failure = assertThrows(
                    AssertionError.class, () -> RawHttp.sendAndReceive(port, "GET / HTTP/1.1\r\n\r\n", 200));

            String message = failure.getMessage();
            assertTrue(message.contains("16 bytes"), message);
            assertTrue(message.contains("HTTP/1.1 400 Bad"), message);
            Path dump = Path.of(message.substring(message.indexOf("thread dump: ") + "thread dump: ".length())
                    .strip());
            assertTrue(
                    Files.readString(dump).contains("aTimeoutFailsWithTheBytesReceivedAndAThreadDump"),
                    dump.toString());
        }
    }

    @Test
    void aTimeoutWithNothingReceivedSaysSo() throws Exception {
        try (var peer = new Peer("", false)) {
            int port = peer.port();
            AssertionError failure = assertThrows(
                    AssertionError.class, () -> RawHttp.sendAndReceive(port, "GET / HTTP/1.1\r\n\r\n", 200));

            assertTrue(failure.getMessage().contains("0 bytes"), failure.getMessage());
        }
    }

    /** Accepts one connection, writes {@code answer}, then closes it or holds it open until closed. */
    private static final class Peer implements AutoCloseable {
        private final ServerSocket server;
        private final CountDownLatch done = new CountDownLatch(1);

        Peer(String answer, boolean close) throws IOException {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                try (Socket socket = server.accept()) {
                    socket.getOutputStream().write(answer.getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    if (!close) {
                        done.await(10, TimeUnit.SECONDS);
                    }
                } catch (IOException _) {
                    // the test is over
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            done.countDown();
            server.close();
        }
    }
}
