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

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The error handling of RFC 9113 that h2spec 2.6.0 checks, over a real socket, so that CI guards it without h2spec:
 * each test names the h2spec case it mirrors. As h2spec does, a test sends the faulty frame on a connection whose
 * preface is done, then reads until a {@code GOAWAY}, a {@code RST_STREAM} or the end of the connection. The h2spec
 * run itself, and its one intended deviation, are described on the Chappe internals page.
 */
@Timeout(60)
class Http2ErrorHandlingTest {

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_PRIORITY = 0x2;
    private static final int TYPE_RST_STREAM = 0x3;
    private static final int TYPE_SETTINGS = 0x4;
    private static final int TYPE_PUSH_PROMISE = 0x5;
    private static final int TYPE_GOAWAY = 0x7;
    private static final int TYPE_WINDOW_UPDATE = 0x8;
    private static final int FLAG_END_STREAM = 0x1;
    private static final int FLAG_ACK = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;
    private static final int FLAG_PRIORITY = 0x20;
    private static final int PROTOCOL_ERROR = 0x1;
    private static final int CANCEL = 0x8;

    /** What the server answered the faulty frame with. */
    private record Outcome(int type, int errorCode) {

        static final Outcome CLOSED = new Outcome(-1, 0);
        static final Outcome NOTHING = new Outcome(-2, 0);

        boolean isClosed() {
            return type == CLOSED.type;
        }

        boolean isProtocolError() {
            return (type == TYPE_GOAWAY || type == TYPE_RST_STREAM) && errorCode == PROTOCOL_ERROR;
        }
    }

    private Server server;
    private int port;

    @BeforeEach
    void setUp() {
        server = Server.builder().port(0).handler(_ -> Response.ok("ok")).build();
        server.start();
        port = server.port();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /** h2spec 3.5/2, over a connection that starts as HTTP/2: a preface wrong past its first bytes ends it. */
    @Test
    void anInvalidPrefaceEndsTheConnection() throws IOException {
        byte[] invalid = "PRI * HTTP/2.0\r\n\r\nXX\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        try (var socket = connect()) {
            socket.getOutputStream().write(invalid);
            socket.getOutputStream().flush();
            Outcome outcome = awaitError(socket.getInputStream());
            assertTrue(outcome.isClosed() || outcome.isProtocolError(), "GOAWAY(PROTOCOL_ERROR): " + outcome);
        }
    }

    /** h2spec 5.1/2: RST_STREAM on an idle stream (BUG-20261211-01). */
    @Test
    void aRstStreamOnAnIdleStreamIsAConnectionError() throws IOException {
        assertConnectionError(frame(TYPE_RST_STREAM, 0, 1, int32(CANCEL)));
    }

    /** h2spec 5.1/3: WINDOW_UPDATE on an idle stream (BUG-20261211-01). */
    @Test
    void aWindowUpdateOnAnIdleStreamIsAConnectionError() throws IOException {
        assertConnectionError(frame(TYPE_WINDOW_UPDATE, 0, 1, int32(100)));
    }

    /** h2spec 5.3.1/1: HEADERS that makes its stream depend on itself (BUG-20261211-02). */
    @Test
    void aHeadersFrameThatDependsOnItselfIsAStreamError() throws IOException {
        byte[] block = get();
        byte[] payload = ByteBuffer.allocate(5 + block.length)
                .putInt(1)
                .put((byte) 15)
                .put(block)
                .array();
        assertStreamError(frame(TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM | FLAG_PRIORITY, 1, payload));
    }

    /** h2spec 5.3.1/2: PRIORITY that makes its stream depend on itself (BUG-20261211-02). */
    @Test
    void aPriorityFrameThatDependsOnItselfIsAStreamError() throws IOException {
        byte[] payload = ByteBuffer.allocate(5).putInt(1).put((byte) 15).array();
        assertStreamError(frame(TYPE_PRIORITY, 0, 1, payload));
    }

    /** h2spec 6.4/1: RST_STREAM on stream 0 (BUG-20261211-01). */
    @Test
    void aRstStreamOnStreamZeroIsAConnectionError() throws IOException {
        assertConnectionError(frame(TYPE_RST_STREAM, 0, 0, int32(CANCEL)));
    }

    /** h2spec 6.4/2: RST_STREAM on an idle stream past the ones opened (BUG-20261211-01). */
    @Test
    void aRstStreamPastTheOpenedStreamsIsAConnectionError() throws IOException {
        assertConnectionError(frame(TYPE_RST_STREAM, 0, 3, int32(CANCEL)));
    }

    /** h2spec 8.1.2/1: a field name with uppercase letters (BUG-20261211-03). */
    @Test
    void anUppercaseFieldNameIsAStreamError() throws IOException {
        assertStreamError(headers(1, get("X-TEST", "ok")));
    }

    /** h2spec 8.1.2.3: a request without {@code :scheme}. */
    @Test
    void aRequestWithoutSchemeIsAStreamError() throws IOException {
        assertStreamError(headers(1, block(":method", "GET", ":authority", "localhost", ":path", "/")));
    }

    /** h2spec 8.2/1: a PUSH_PROMISE from the client (BUG-20261211-04). */
    @Test
    void aPushPromiseFromTheClientIsAConnectionError() throws IOException {
        byte[] block = get();
        byte[] payload =
                ByteBuffer.allocate(4 + block.length).putInt(2).put(block).array();
        assertConnectionError(frame(TYPE_PUSH_PROMISE, FLAG_END_HEADERS, 1, payload));
    }

    private void assertConnectionError(byte[] frame) throws IOException {
        Outcome outcome = exchange(frame);
        assertTrue(
                outcome.isClosed() || (outcome.type() == TYPE_GOAWAY && outcome.errorCode() == PROTOCOL_ERROR),
                "GOAWAY(PROTOCOL_ERROR): " + outcome);
    }

    private void assertStreamError(byte[] frame) throws IOException {
        Outcome outcome = exchange(frame);
        assertTrue(outcome.isClosed() || outcome.isProtocolError(), "RST_STREAM(PROTOCOL_ERROR): " + outcome);
    }

    /** Sends the preface and SETTINGS, waits for the server's SETTINGS acknowledged, sends {@code frame}. */
    private Outcome exchange(byte[] frame) throws IOException {
        try (var socket = connect()) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            out.write(PREFACE);
            out.write(frame(TYPE_SETTINGS, 0, 0, new byte[0]));
            out.flush();
            awaitSettingsAck(in, out);
            out.write(frame);
            out.flush();
            return awaitError(in);
        }
    }

    private Socket connect() throws IOException {
        var socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(5_000);
        return socket;
    }

    /** Reads until the server acknowledged the client's SETTINGS, acknowledging the server's own. */
    private static void awaitSettingsAck(InputStream in, OutputStream out) throws IOException {
        while (true) {
            int[] head = readHead(in);
            in.readNBytes(head[0]);
            if (head[1] != TYPE_SETTINGS) continue;
            if ((head[2] & FLAG_ACK) != 0) return;
            out.write(frame(TYPE_SETTINGS, FLAG_ACK, 0, new byte[0]));
            out.flush();
        }
    }

    /** Reads up to a GOAWAY, a RST_STREAM or the end of the connection; {@link Outcome#NOTHING} on a timeout. */
    private static Outcome awaitError(InputStream in) throws IOException {
        try {
            while (true) {
                int[] head = readHead(in);
                byte[] payload = in.readNBytes(head[0]);
                if (payload.length < head[0]) return Outcome.CLOSED;
                if (head[1] == TYPE_GOAWAY)
                    return new Outcome(
                            TYPE_GOAWAY, ByteBuffer.wrap(payload, 4, 4).getInt());
                if (head[1] == TYPE_RST_STREAM)
                    return new Outcome(TYPE_RST_STREAM, ByteBuffer.wrap(payload).getInt());
            }
        } catch (SocketTimeoutException _) {
            return Outcome.NOTHING;
        } catch (EOFException | SocketException _) {
            return Outcome.CLOSED;
        }
    }

    /** The length, type and flags of the next frame. */
    private static int[] readHead(InputStream in) throws IOException {
        byte[] head = in.readNBytes(9);
        if (head.length < 9) throw new EOFException("the server closed the connection");
        int length = ((head[0] & 0xFF) << 16) | ((head[1] & 0xFF) << 8) | (head[2] & 0xFF);
        return new int[] {length, head[3] & 0xFF, head[4] & 0xFF};
    }

    private static byte[] frame(int type, int flags, int streamId, byte[] payload) {
        return ByteBuffer.allocate(9 + payload.length)
                .put((byte) (payload.length >>> 16))
                .put((byte) (payload.length >>> 8))
                .put((byte) payload.length)
                .put((byte) type)
                .put((byte) flags)
                .putInt(streamId)
                .put(payload)
                .array();
    }

    private static byte[] headers(int streamId, byte[] block) {
        return frame(TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM, streamId, block);
    }

    private static byte[] int32(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }

    /** A GET of {@code /} to {@code localhost} over {@code http}, then {@code extra} name/value pairs. */
    private static byte[] get(String... extra) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(block(":method", "GET", ":scheme", "http", ":authority", "localhost", ":path", "/"));
        out.writeBytes(block(extra));
        return out.toByteArray();
    }

    /** The fields as literals without indexing and new names (RFC 7541 §6.2.2), short strings only. */
    private static byte[] block(String... namesAndValues) {
        var out = new ByteArrayOutputStream();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            out.write(0);
            string(out, namesAndValues[i]);
            string(out, namesAndValues[i + 1]);
        }
        return out.toByteArray();
    }

    private static void string(ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        out.write(bytes.length);
        out.writeBytes(bytes);
    }
}
