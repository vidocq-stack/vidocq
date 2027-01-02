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
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.OpenFiles;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.h2.HpackDecoder;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2ConnectionException;
import io.vidocq.transport.chappe.http.internal.Http2ServerResources;
import io.vidocq.transport.chappe.http.internal.OrphanedHandlers;

/**
 * A client talking to an {@link Http2Connection} that runs on a thread of its own: the client's frames go through a
 * pipe, as the test sends them; what the server writes is parsed into frames as it arrives, and a test waits for the
 * frame it expects.
 */
public final class H2Peer implements AutoCloseable {

    public static final int TYPE_DATA = 0x0;
    public static final int TYPE_HEADERS = 0x1;
    public static final int TYPE_RST_STREAM = 0x3;
    public static final int TYPE_SETTINGS = 0x4;
    public static final int TYPE_GOAWAY = 0x7;
    public static final int TYPE_WINDOW_UPDATE = 0x8;
    public static final int FLAG_END_STREAM = 0x1;
    public static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    public static final int CANCEL = 0x8;

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /**
     * A frame the server wrote: its payload {@code length}, the {@code errorCode} of a RST_STREAM or GOAWAY frame (0
     * otherwise), {@code headers}, the decoded block of a HEADERS frame, empty otherwise, and {@code text}, the payload
     * of a DATA frame read as ISO-8859-1, empty otherwise.
     */
    public record Frame(
            int type, int flags, int streamId, int length, int errorCode, Map<String, String> headers, String text) {

        public boolean endStream() {
            return (flags & FLAG_END_STREAM) != 0;
        }
    }

    private final Pipe pipe;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition arrived = lock.newCondition();
    private final List<Frame> frames = new ArrayList<>(); // guarded by lock
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream(); // guarded by lock
    private final HpackDecoder decoder = new HpackDecoder(4096, 64 * 1024); // guarded by lock
    private final Thread connection;

    /**
     * Starts a connection serving {@code handler} with {@code config}, and sends it the preface and a SETTINGS frame
     * of {@code settings} (identifier, value pairs).
     */
    public H2Peer(Handler handler, ServerConfig config, int... settings) throws IOException {
        this(handler, config, OpenFiles.unlimited(), settings);
    }

    /**
     * As above, for a server that holds at most the files {@code serverFiles} counts open at once, for all its
     * connections.
     */
    public H2Peer(Handler handler, ServerConfig config, OpenFiles serverFiles, int... settings) throws IOException {
        this.pipe = Pipe.open();
        WritableByteChannel serverOut = new WritableByteChannel() {
            private boolean open = true;

            @Override
            public int write(ByteBuffer src) {
                return received(src);
            }

            @Override
            public boolean isOpen() {
                return open;
            }

            @Override
            public void close() {
                open = false;
            }
        };
        var http2 = new Http2Connection(
                pipe.source(),
                serverOut,
                new ConnectionInfo(0, null, null, null),
                handler,
                config,
                ByteBuffer.allocate(16_384 + 9).flip(),
                new Http2ServerResources(
                        new OrphanedHandlers(), task -> Thread.ofVirtual().start(task), serverFiles));
        this.connection = Thread.ofVirtual().name("h2-peer-connection").start(http2::run);
        var payload = ByteBuffer.allocate(6 * (settings.length / 2));
        for (int i = 0; i + 1 < settings.length; i += 2) {
            payload.putShort((short) settings[i]).putInt(settings[i + 1]);
        }
        var start = new ByteArrayOutputStream();
        start.writeBytes(PREFACE);
        start.writeBytes(H2Wire.frame(TYPE_SETTINGS, 0, 0, payload.array()));
        send(start.toByteArray());
    }

    /** Sends {@code bytes}, one frame or more, to the server. */
    public void send(byte[] bytes) throws IOException {
        var buffer = ByteBuffer.wrap(bytes);
        synchronized (pipe) {
            while (buffer.hasRemaining()) {
                pipe.sink().write(buffer);
            }
        }
    }

    /** A WINDOW_UPDATE of {@code increment} on {@code streamId}, 0 for the connection. */
    public static byte[] windowUpdate(int streamId, int increment) {
        return H2Wire.frame(
                TYPE_WINDOW_UPDATE,
                0,
                streamId,
                ByteBuffer.allocate(4).putInt(increment).array());
    }

    /** A DATA frame of {@code length} bytes on {@code streamId}. */
    public static byte[] data(int streamId, int length, boolean endStream) {
        return H2Wire.frame(TYPE_DATA, endStream ? FLAG_END_STREAM : 0, streamId, new byte[length]);
    }

    /** The first frame {@code expected} matches, waiting for it up to {@code timeout}; {@code null} if none came. */
    public Frame await(Predicate<Frame> expected, Duration timeout) throws InterruptedException {
        long left = timeout.toNanos();
        lock.lock();
        try {
            while (true) {
                for (Frame frame : frames) {
                    if (expected.test(frame)) return frame;
                }
                if (left <= 0) return null;
                left = arrived.awaitNanos(left);
            }
        } finally {
            lock.unlock();
        }
    }

    /** The DATA payload bytes the server sent on {@code streamId} so far. */
    public long dataBytes(int streamId) {
        lock.lock();
        try {
            return frames.stream()
                    .filter(f -> f.type() == TYPE_DATA && f.streamId() == streamId)
                    .mapToLong(Frame::length)
                    .sum();
        } finally {
            lock.unlock();
        }
    }

    public static Predicate<Frame> reset(int streamId) {
        return f -> f.type() == TYPE_RST_STREAM && f.streamId() == streamId;
    }

    public static Predicate<Frame> endOf(int streamId) {
        return f -> f.streamId() == streamId && (f.type() == TYPE_DATA || f.type() == TYPE_HEADERS) && f.endStream();
    }

    /** The trailers of a gRPC call on {@code streamId} with this {@code grpc-status}. */
    public static Predicate<Frame> grpcStatus(int streamId, String status) {
        return f -> f.type() == TYPE_HEADERS
                && f.streamId() == streamId
                && status.equals(f.headers().get("grpc-status"));
    }

    /** A DATA frame on {@code streamId} whose payload, read as ISO-8859-1, holds {@code text}. */
    public static Predicate<Frame> dataHolding(int streamId, String text) {
        return f ->
                f.type() == TYPE_DATA && f.streamId() == streamId && f.text().contains(text);
    }

    public static Predicate<Frame> status(int streamId, String status) {
        return f -> f.type() == TYPE_HEADERS
                && f.streamId() == streamId
                && status.equals(f.headers().get(":status"));
    }

    private int received(ByteBuffer src) {
        int n = src.remaining();
        byte[] bytes = new byte[n];
        src.get(bytes);
        lock.lock();
        try {
            pending.writeBytes(bytes);
            var buffer = ByteBuffer.wrap(pending.toByteArray());
            while (buffer.remaining() >= 9) {
                int length = ((buffer.get(buffer.position()) & 0xFF) << 16)
                        | ((buffer.get(buffer.position() + 1) & 0xFF) << 8)
                        | (buffer.get(buffer.position() + 2) & 0xFF);
                if (buffer.remaining() < 9 + length) break;
                buffer.position(buffer.position() + 3);
                int type = buffer.get() & 0xFF;
                int flags = buffer.get() & 0xFF;
                int streamId = buffer.getInt() & 0x7FFF_FFFF;
                byte[] payload = new byte[length];
                buffer.get(payload);
                String text = type == TYPE_DATA ? new String(payload, StandardCharsets.ISO_8859_1) : "";
                frames.add(new Frame(
                        type, flags, streamId, length, errorCode(type, payload), decode(type, payload), text));
            }
            pending.reset();
            pending.write(buffer.array(), buffer.position(), buffer.remaining());
            arrived.signalAll();
        } finally {
            lock.unlock();
        }
        return n;
    }

    /** The error code of a RST_STREAM frame (its first 4 bytes) or a GOAWAY frame (the 4 after the last stream id). */
    private static int errorCode(int type, byte[] payload) {
        if (type == TYPE_RST_STREAM && payload.length >= 4)
            return ByteBuffer.wrap(payload, 0, 4).getInt();
        if (type == TYPE_GOAWAY && payload.length >= 8)
            return ByteBuffer.wrap(payload, 4, 4).getInt();
        return 0;
    }

    private Map<String, String> decode(int type, byte[] payload) {
        Map<String, String> headers = new HashMap<>();
        if (type == TYPE_HEADERS) {
            try {
                decoder.decode(ByteBuffer.wrap(payload), headers::put);
            } catch (Http2ConnectionException e) {
                throw new AssertionError("the server wrote a header block that does not decode", e);
            }
        }
        return headers;
    }

    /** Ends the client's side: the connection reads the end of its stream, cancels its streams and ends. */
    @Override
    public void close() throws IOException, InterruptedException {
        pipe.sink().close();
        if (!connection.join(Duration.ofSeconds(10))) {
            throw new AssertionError("the connection did not end");
        }
        pipe.source().close();
    }
}
