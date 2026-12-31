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
package io.vidocq.transport.chappe.testsupport.h2;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.h2.HpackDecoder;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2ConnectionException;
import io.vidocq.transport.chappe.http.internal.Http2ServerResources;
import io.vidocq.transport.chappe.http.internal.OrphanedHandlers;

/**
 * Runs an {@link Http2Connection} over bytes in memory: the client's frames are read, then the end of the stream,
 * once the stream handlers the test expects have ended; what the server wrote is parsed back into frames.
 */
public final class H2Wire {

    public static final int TYPE_DATA = 0x0;
    public static final int TYPE_HEADERS = 0x1;
    public static final int TYPE_RST_STREAM = 0x3;
    public static final int TYPE_SETTINGS = 0x4;
    public static final int TYPE_PING = 0x6;
    public static final int TYPE_GOAWAY = 0x7;
    public static final int FLAG_END_STREAM = 0x1;
    public static final int FLAG_ACK = 0x1;
    public static final int FLAG_END_HEADERS = 0x4;

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /**
     * A frame the server wrote: {@code errorCode} is the error code of a RST_STREAM or GOAWAY frame, 0 otherwise;
     * {@code headers} is the decoded block of a HEADERS frame, empty otherwise; {@code length} the length of its payload.
     */
    public record Frame(int type, int flags, int streamId, int errorCode, Map<String, String> headers, int length) {}

    /** The error code a RST_STREAM or GOAWAY payload carries, 0 for any other frame. */
    private static int errorCode(int type, byte[] payload) {
        return switch (type) {
            case TYPE_RST_STREAM -> ByteBuffer.wrap(payload, 0, 4).getInt();
            case TYPE_GOAWAY -> ByteBuffer.wrap(payload, 4, 4).getInt();
            default -> 0;
        };
    }

    private H2Wire() {}

    /**
     * Runs a connection that reads the preface, an empty SETTINGS and {@code frames}, then the end of the stream once
     * {@code handlers} stream tasks have ended, each on a thread of its own.
     *
     * @return the frames the server wrote
     */
    public static List<Frame> exchange(Handler handler, int handlers, byte[]... frames) {
        var ended = new CountDownLatch(handlers);
        Executor streams = task -> Thread.ofVirtual().start(() -> {
            try {
                task.run();
            } finally {
                ended.countDown();
            }
        });
        return exchange(handler, streams, ended, frames);
    }

    /** As above, with the executor of the streams given, and the end of the stream once {@code ended} is open. */
    public static List<Frame> exchange(Handler handler, Executor streams, CountDownLatch ended, byte[]... frames) {
        var wire = new ByteArrayOutputStream();
        new Http2Connection(
                        new HeldChannel(client(frames), ended),
                        Channels.newChannel(wire),
                        new ConnectionInfo(0, null, null, null),
                        handler,
                        ServerConfig.DEFAULT,
                        ByteBuffer.allocate(1024).flip(),
                        new Http2ServerResources(new OrphanedHandlers(), streams))
                .run();
        return parse(wire.toByteArray());
    }

    /**
     * As above, on a connection no server owns (the public constructor): its stream handlers run on threads it starts
     * itself; the end of the stream once {@code ended} is open.
     */
    public static List<Frame> exchangeWithoutServer(Handler handler, CountDownLatch ended, byte[]... frames) {
        var wire = new ByteArrayOutputStream();
        new Http2Connection(
                        new HeldChannel(client(frames), ended),
                        Channels.newChannel(wire),
                        new ConnectionInfo(0, null, null, null),
                        handler,
                        ServerConfig.DEFAULT,
                        ByteBuffer.allocate(1024).flip())
                .run();
        return parse(wire.toByteArray());
    }

    /** The preface, an empty SETTINGS, then {@code frames}. */
    private static byte[] client(byte[]... frames) {
        var client = new ByteArrayOutputStream();
        client.writeBytes(PREFACE);
        client.writeBytes(frame(TYPE_SETTINGS, 0, 0, new byte[0]));
        for (byte[] frame : frames) client.writeBytes(frame);
        return client.toByteArray();
    }

    public static byte[] frame(int type, int flags, int streamId, byte[] payload) {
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

    /** A HEADERS frame of one block, END_STREAM when {@code endStream}. */
    public static byte[] headers(int streamId, boolean endStream, byte[] block) {
        return frame(TYPE_HEADERS, FLAG_END_HEADERS | (endStream ? FLAG_END_STREAM : 0), streamId, block);
    }

    /** A GOAWAY frame on {@code streamId}, last stream 0, with {@code errorCode}. */
    public static byte[] goaway(int streamId, int errorCode) {
        return frame(
                TYPE_GOAWAY,
                0,
                streamId,
                ByteBuffer.allocate(8).putInt(0).putInt(errorCode).array());
    }

    /** The fields as literals without indexing and new names (RFC 7541 §6.2.2), short strings only. */
    public static byte[] block(String... namesAndValues) {
        var out = new ByteArrayOutputStream();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            out.write(0);
            string(out, namesAndValues[i]);
            string(out, namesAndValues[i + 1]);
        }
        return out.toByteArray();
    }

    /** A GET of {@code /} over {@code http} to {@code localhost}, then {@code extra} name/value pairs. */
    public static byte[] get(String... extra) {
        return request("GET", "http", "localhost", extra);
    }

    /**
     * A request of {@code /} with this {@code :method}, {@code :scheme} and {@code :authority} ({@code null}: none),
     * then {@code extra} name/value pairs.
     */
    public static byte[] request(String method, String scheme, String authority, String... extra) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(block(":method", method, ":scheme", scheme));
        if (authority != null) out.writeBytes(block(":authority", authority));
        out.writeBytes(block(":path", "/"));
        out.writeBytes(block(extra));
        return out.toByteArray();
    }

    /** The {@code :status} of the response on {@code streamId}, or {@code null}. */
    public static String status(List<Frame> frames, int streamId) {
        for (Frame f : frames) {
            if (f.type() == TYPE_HEADERS
                    && f.streamId() == streamId
                    && f.headers().containsKey(":status")) {
                return f.headers().get(":status");
            }
        }
        return null;
    }

    /** The first frame of {@code type}, or {@code null}. */
    public static Frame first(List<Frame> frames, int type) {
        for (Frame f : frames) {
            if (f.type() == type) return f;
        }
        return null;
    }

    private static void string(ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        out.write(bytes.length);
        out.writeBytes(bytes);
    }

    private static List<Frame> parse(byte[] bytes) {
        var decoder = new HpackDecoder(4096, 64 * 1024);
        var frames = new ArrayList<Frame>();
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.remaining() >= 9) {
            int length = ((buffer.get() & 0xFF) << 16) | ((buffer.get() & 0xFF) << 8) | (buffer.get() & 0xFF);
            int type = buffer.get() & 0xFF;
            int flags = buffer.get() & 0xFF;
            int streamId = buffer.getInt() & 0x7FFFFFFF;
            byte[] payload = new byte[length];
            buffer.get(payload);
            Map<String, String> headers = new HashMap<>();
            if (type == TYPE_HEADERS) {
                try {
                    decoder.decode(ByteBuffer.wrap(payload), headers::put);
                } catch (Http2ConnectionException e) {
                    throw new AssertionError("the server wrote a header block that does not decode", e);
                }
            }
            frames.add(new Frame(type, flags, streamId, errorCode(type, payload), headers, length));
        }
        return frames;
    }

    /** Serves {@code bytes}, then the end of the stream once {@code ended} is open (30 s at most). */
    private static final class HeldChannel implements ReadableByteChannel {

        private final ByteBuffer bytes;
        private final CountDownLatch ended;
        private boolean open = true;

        HeldChannel(byte[] bytes, CountDownLatch ended) {
            this.bytes = ByteBuffer.wrap(bytes);
            this.ended = ended;
        }

        @Override
        public int read(ByteBuffer dst) {
            if (bytes.hasRemaining()) {
                int n = Math.min(dst.remaining(), bytes.remaining());
                dst.put(bytes.slice(bytes.position(), n));
                bytes.position(bytes.position() + n);
                return n;
            }
            try {
                if (!ended.await(30, TimeUnit.SECONDS)) throw new AssertionError("the stream handlers did not end");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return -1;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }
}
