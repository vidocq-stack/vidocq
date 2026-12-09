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
package io.vidocq.chappe.http.h2;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.ServerConfig;
import io.vidocq.chappe.http.ConnectionInfo;
import io.vidocq.chappe.http.internal.OrphanedHandlers;

import org.junit.jupiter.api.Test;

/**
 * The handler of each HTTP/2 stream runs on the executor the server gives the connection, so that stopping the
 * server interrupts it and waits for it (BUG-20261209-113). A task the executor rejects, the server stopping, is a
 * stream refused with RST_STREAM(REFUSED_STREAM), not a defect that fails the connection.
 */
class Http2StreamExecutorTest {

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_RST_STREAM = 0x3;
    private static final int TYPE_SETTINGS = 0x4;
    private static final int TYPE_GOAWAY = 0x7;
    private static final int END_STREAM_AND_HEADERS = 0x5;

    @Test
    void theHandlerOfAStreamRunsOnTheGivenExecutor() {
        var tasks = new AtomicInteger();
        var wire = new ByteArrayOutputStream();
        connection(clientFrames(), wire, task -> {
                    tasks.incrementAndGet();
                    // On a thread of its own, which the task names, waited for: the response is written before the
                    // loop reads EOF, and the JUnit thread keeps its name.
                    var thread = Thread.ofVirtual().start(task);
                    try {
                        thread.join();
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                })
                .run();

        assertEquals(1, tasks.get(), "one task per stream");
        assertTrue(framesOfType(wire.toByteArray(), TYPE_HEADERS).contains(1), "the stream is answered");
    }

    @Test
    void aStreamTheExecutorRejectsIsRefused() {
        var wire = new ByteArrayOutputStream();
        connection(clientFrames(), wire, _ -> {
                    throw new RejectedExecutionException("stopping");
                })
                .run();

        byte[] bytes = wire.toByteArray();
        assertEquals(List.of(1), framesOfType(bytes, TYPE_RST_STREAM), "the stream is refused");
        assertEquals(Http2ErrorCode.REFUSED_STREAM.code(), rstErrorCode(bytes));
        assertEquals(List.of(), framesOfType(bytes, TYPE_GOAWAY), "the connection does not fail");
    }

    private static Http2Connection connection(
            byte[] client, ByteArrayOutputStream wire, java.util.concurrent.Executor streams) {
        return new Http2Connection(
                Channels.newChannel(new ByteArrayInputStream(client)),
                Channels.newChannel(wire),
                new ConnectionInfo(0, null, null, null),
                _ -> Response.ok("served"),
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(1024).flip(),
                new OrphanedHandlers(),
                streams);
    }

    /** The preface, an empty SETTINGS and a GET on stream 1 that ends it; then the end of the stream. */
    private static byte[] clientFrames() {
        var out = new ByteArrayOutputStream();
        out.writeBytes(PREFACE);
        out.writeBytes(frame(TYPE_SETTINGS, 0, 0, new byte[0]));
        var block = new ByteArrayOutputStream();
        literal(block, ":method", "GET");
        literal(block, ":scheme", "http");
        literal(block, ":authority", "localhost");
        literal(block, ":path", "/");
        out.writeBytes(frame(TYPE_HEADERS, END_STREAM_AND_HEADERS, 1, block.toByteArray()));
        return out.toByteArray();
    }

    /** A literal field without indexing and a new name (RFC 7541 §6.2.2), short strings only. */
    private static void literal(ByteArrayOutputStream out, String name, String value) {
        out.write(0);
        out.write(name.length());
        out.writeBytes(name.getBytes(StandardCharsets.ISO_8859_1));
        out.write(value.length());
        out.writeBytes(value.getBytes(StandardCharsets.ISO_8859_1));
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

    /** The streams of the frames of {@code type} the server wrote, in order. */
    private static List<Integer> framesOfType(byte[] bytes, int type) {
        var streams = new ArrayList<Integer>();
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.remaining() >= 9) {
            int length = ((buffer.get() & 0xFF) << 16) | ((buffer.get() & 0xFF) << 8) | (buffer.get() & 0xFF);
            int frameType = buffer.get() & 0xFF;
            buffer.get(); // flags
            int streamId = buffer.getInt() & 0x7FFFFFFF;
            if (frameType == type) streams.add(streamId);
            buffer.position(buffer.position() + length);
        }
        return streams;
    }

    /** The error code of the first RST_STREAM the server wrote, or -1. */
    private static int rstErrorCode(byte[] bytes) {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.remaining() >= 9) {
            int length = ((buffer.get() & 0xFF) << 16) | ((buffer.get() & 0xFF) << 8) | (buffer.get() & 0xFF);
            int frameType = buffer.get() & 0xFF;
            buffer.get(); // flags
            buffer.getInt(); // stream id
            if (frameType == TYPE_RST_STREAM) return buffer.getInt();
            buffer.position(buffer.position() + length);
        }
        return -1;
    }
}
