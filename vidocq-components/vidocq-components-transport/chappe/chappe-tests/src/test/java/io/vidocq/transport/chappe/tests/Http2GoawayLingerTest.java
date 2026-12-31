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

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@code GOAWAY} that ends an HTTP/2 connection on a connection error must reach the client (RFC 9113 §5.4.1,
 * §6.8). The server closed at once after writing it: with frames of the client still unread in its receive buffer,
 * the close made the TCP stack answer with a reset, and the reset could destroy the {@code GOAWAY} before the client
 * read it (BUG-20261211-05). The server now half-closes after the {@code GOAWAY}, drains what the client still sends
 * for a bounded time, then closes, as HTTP/1.1 does (RFC 9112 §9.6).
 */
@Timeout(60)
class Http2GoawayLingerTest {

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int TYPE_RST_STREAM = 0x3;
    private static final int TYPE_SETTINGS = 0x4;
    private static final int TYPE_PING = 0x6;
    private static final int TYPE_GOAWAY = 0x7;
    private static final int PROTOCOL_ERROR = 0x1;

    private Server server;
    private int port;

    @BeforeEach
    void setUp() {
        server = Server.builder().port(0).handler(_ -> Response.ok()).build();
        server.start();
        port = server.port();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void theGoawaySurvivesFramesTheServerNeverRead() throws Exception {
        var client = new ByteArrayOutputStream();
        client.writeBytes(PREFACE);
        client.writeBytes(frame(TYPE_SETTINGS, 0, new byte[0]));
        client.writeBytes(
                frame(TYPE_RST_STREAM, 0, ByteBuffer.allocate(4).putInt(0).array())); // connection error
        for (int i = 0; i < 4_000; i++) client.writeBytes(frame(TYPE_PING, 0, new byte[8])); // 68 KiB never read

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(client.toByteArray());
            out.flush();
            pause(300); // the server answers and closes before the client reads
            byte[] received = readToEof(socket.getInputStream());

            assertEquals(PROTOCOL_ERROR, goawayError(received), "the client reads the GOAWAY, then the end of stream");
        }
    }

    /** Lingering is bounded: a client that never stops sending is cut off, not drained forever. */
    @Test
    void lingeringIsBoundedForAClientThatKeepsSending() throws Exception {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(PREFACE);
            out.write(frame(TYPE_SETTINGS, 0, new byte[0]));
            out.write(frame(TYPE_RST_STREAM, 0, ByteBuffer.allocate(4).putInt(0).array()));
            out.flush();

            long start = System.nanoTime();
            assertThrows(
                    IOException.class,
                    () -> keepSending(out, start),
                    "the server must end a connection that keeps sending after its GOAWAY");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs < 8_000, "lingering must be bounded, took " + elapsedMs + " ms");
        }
    }

    /** Sends a PING every 20 ms for 15 s from {@code start}, or until a write fails. */
    private static void keepSending(OutputStream out, long start) throws IOException {
        byte[] ping = frame(TYPE_PING, 0, new byte[8]);
        while (System.nanoTime() - start < 15_000_000_000L) {
            out.write(ping);
            out.flush();
            pause(20);
        }
    }

    /**
     * Lets {@code millis} pass: the client must stay silent while the server acts on its own, and there is no state of
     * the server to wait for that a client can see without reading, which would hide the reset.
     */
    private static void pause(long millis) {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        for (long left = millis * 1_000_000L; left > 0; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }

    private static byte[] frame(int type, int streamId, byte[] payload) {
        return ByteBuffer.allocate(9 + payload.length)
                .put((byte) (payload.length >>> 16))
                .put((byte) (payload.length >>> 8))
                .put((byte) payload.length)
                .put((byte) type)
                .put((byte) 0)
                .putInt(streamId)
                .put(payload)
                .array();
    }

    /** The error code of the first GOAWAY among {@code bytes}, the frames the server wrote; -1 when none. */
    private static int goawayError(byte[] bytes) {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.remaining() >= 9) {
            int length = ((buffer.get() & 0xFF) << 16) | ((buffer.get() & 0xFF) << 8) | (buffer.get() & 0xFF);
            int type = buffer.get() & 0xFF;
            buffer.get(); // flags
            buffer.getInt(); // stream
            if (buffer.remaining() < length) return -1;
            if (type == TYPE_GOAWAY && length >= 8) return buffer.getInt(buffer.position() + 4);
            buffer.position(buffer.position() + length);
        }
        return -1;
    }

    private static byte[] readToEof(InputStream in) throws IOException {
        var buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }
}
