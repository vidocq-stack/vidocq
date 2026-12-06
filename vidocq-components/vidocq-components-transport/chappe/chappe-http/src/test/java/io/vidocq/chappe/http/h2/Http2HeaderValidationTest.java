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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import io.vidocq.chappe.api.Headers;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.ServerConfig;
import io.vidocq.chappe.http.ConnectionInfo;

import org.junit.jupiter.api.Test;

/**
 * The header section a client sent over HTTP/2 is checked field by field before the stream is served
 * (RFC 9113 §8.2, §8.3, BUG-20261206-01): a field of no syntax, a {@code host} naming another entity
 * than the {@code :authority}, or a method Chappe does not implement is answered on its stream alone
 * — 400, or 501 — never by ending the connection, and the handler never sees it. Trailers carry no
 * field only the header section may: one sent as a trailer is dropped, never delivered.
 *
 * <p>The frame loop of these tests is kept alive until the assertions ran: the peer serves its bytes
 * and then blocks ({@link PeerChannel}), so the stream threads write their answers to the wire
 * instead of being cancelled by the connection ending at once. The assertions wait on the writes
 * ({@link Wire}), never on a poll of the clock.
 */
class Http2HeaderValidationTest {

    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_GOAWAY = 0x7;
    private static final int FLAG_END_STREAM = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EMPTY_SETTINGS = {0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00};

    // -------------------------------------------------------------------------
    // The initial header section
    // -------------------------------------------------------------------------

    @Test
    void aWellFormedRequestIsServedWithTheHostAddedFromTheAuthority() throws Exception {
        var captured = new AtomicReference<io.vidocq.chappe.api.Request>();
        var handled = new CountDownLatch(1);
        byte[] block = concat(
                literal(":method", "GET"),
                literal(":scheme", "http"),
                literal(":authority", "example.com"),
                literal(":path", "/"));
        var peer = new PeerChannel(
                concat(PREFACE, EMPTY_SETTINGS, headersFrame(1, FLAG_END_HEADERS | FLAG_END_STREAM, block)));
        var wire = new Wire();
        var connection = new Http2Connection(
                peer,
                wire,
                new ConnectionInfo(0, null, null, null),
                request -> {
                    captured.set(request);
                    handled.countDown();
                    return Response.ok("served");
                },
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(1024).flip());

        var runner = Thread.ofVirtual().start(connection::run);
        try {
            assertTrue(handled.await(5, TimeUnit.SECONDS), "the handler ran");
            assertEquals(200, awaitResponseStatus(wire, 1));
            // The host the :authority names is added once the pseudo-headers are compacted (CHAPPE-047).
            assertEquals("example.com", headerValue(captured.get().headers(), "host"));
        } finally {
            peer.open();
            runner.join(5_000);
        }
    }

    @Test
    void aRequestWithoutAuthorityIsServedWhenItsHostFieldIsWellFormed() throws Exception {
        var handled = new CountDownLatch(1);
        byte[] block = concat(
                literal(":method", "GET"),
                literal(":scheme", "http"),
                literal(":path", "/"),
                literal("host", "example.com"));
        var peer = new PeerChannel(
                concat(PREFACE, EMPTY_SETTINGS, headersFrame(1, FLAG_END_HEADERS | FLAG_END_STREAM, block)));
        var wire = new Wire();
        var connection = new Http2Connection(
                peer,
                wire,
                new ConnectionInfo(0, null, null, null),
                request -> {
                    handled.countDown();
                    return Response.ok("served");
                },
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(1024).flip());

        var runner = Thread.ofVirtual().start(connection::run);
        try {
            assertTrue(handled.await(5, TimeUnit.SECONDS), "the handler ran");
            assertEquals(200, awaitResponseStatus(wire, 1));
        } finally {
            peer.open();
            runner.join(5_000);
        }
    }

    @Test
    void anUppercaseFieldNameIsRefusedWith400() throws Exception {
        // A name with an uppercase is no field name of a request (RFC 9113 §8.2.1): 400 on the stream,
        // not INTERNAL_ERROR on the connection (BUG-20261206-01).
        assertEquals(400, refusedWith(new String[][] {
            {":method", "GET"},
            {":scheme", "http"},
            {":authority", "example.com"},
            {":path", "/"},
            {"X-Bad", "1"},
        }));
    }

    @Test
    void anEmptyFieldNameIsRefusedWith400() throws Exception {
        // A field with no name: dropped from the list, the request refused, no charAt(0) on an empty name.
        assertEquals(400, refusedWith(new String[][] {
            {":method", "GET"},
            {":scheme", "http"},
            {":authority", "example.com"},
            {":path", "/"},
            {"", "value"},
        }));
    }

    @Test
    void aFieldValueWithLeadingWhitespaceIsRefusedWith400() throws Exception {
        // A value of leading or trailing SP or HTAB is no field value (RFC 9110 §5.5).
        assertEquals(400, refusedWith(new String[][] {
            {":method", "GET"},
            {":scheme", "http"},
            {":authority", "example.com"},
            {":path", "/"},
            {"x-padded", " padded"},
        }));
    }

    @Test
    void anAuthorityOfNoHostFormIsRefusedWith400() throws Exception {
        // A :authority of no host[:port] form moved uri()'s path away from the matched one.
        assertEquals(400, refusedWith(new String[][] {
            {":method", "GET"},
            {":scheme", "http"},
            {":authority", "bad authority"},
            {":path", "/"},
        }));
    }

    @Test
    void aHostFieldNamingAnotherEntityThanTheAuthorityIsRefusedWith400() throws Exception {
        // RFC 9113 §8.3.1: the host field and the :authority name the same entity, or the request is
        // malformed — the host field used to win over the authority and be served (BUG-20261206-01).
        assertEquals(400, refusedWith(new String[][] {
            {":method", "GET"},
            {":scheme", "http"},
            {":authority", "example.com"},
            {":path", "/"},
            {"host", "another.example"},
        }));
    }

    @Test
    void duplicateHostFieldsAreRefusedWith400() throws Exception {
        assertEquals(400, refusedWith(new String[][] {
            {":method", "GET"},
            {":scheme", "http"},
            {":authority", "example.com"},
            {":path", "/"},
            {"host", "a.example"},
            {"host", "b.example"},
        }));
    }

    @Test
    void aHostFieldOfNoHostFormIsRefusedWith400() throws Exception {
        assertEquals(400, refusedWith(new String[][] {
            {":method", "GET"},
            {":scheme", "http"},
            {":authority", "example.com"},
            {":path", "/"},
            {"host", "bad host"},
        }));
    }

    @Test
    void aMethodChappeDoesNotImplementIsRefusedWith501() throws Exception {
        // A method is a case-sensitive token (RFC 9110 §9.1): BREW is refused 501 on its stream,
        // it does not fail the connection (BUG-20261205-104).
        assertEquals(501, refusedWith(new String[][] {
            {":method", "BREW"},
            {":scheme", "http"},
            {":authority", "example.com"},
            {":path", "/"},
        }));
    }

    // -------------------------------------------------------------------------
    // Trailers
    // -------------------------------------------------------------------------

    @Test
    void trailersDropTheFieldsOnlyTheHeaderSectionMayCarry() throws Exception {
        // The handler is held until the frame loop read the trailers frame: a handler that ended
        // first would close the stream, and its trailers would be invalid stream IDs.
        var gate = new CountDownLatch(1);
        var captured = new AtomicReference<io.vidocq.chappe.api.Request>();
        var done = new CountDownLatch(1);
        byte[] requestBlock = concat(
                literal(":method", "GET"),
                literal(":scheme", "http"),
                literal(":authority", "example.com"),
                literal(":path", "/"));
        byte[] trailerBlock = concat(
                literal("x-trailer", "kept"), literal("content-length", "42"), literal("TRANSFER-ENCODING", "chunked"));
        var peer = new PeerChannel(concat(
                PREFACE,
                EMPTY_SETTINGS,
                headersFrame(1, FLAG_END_HEADERS, requestBlock),
                headersFrame(1, FLAG_END_HEADERS | FLAG_END_STREAM, trailerBlock)));
        var wire = new Wire();
        var connection = new Http2Connection(
                peer,
                wire,
                new ConnectionInfo(0, null, null, null),
                request -> {
                    gate.await(5, TimeUnit.SECONDS);
                    captured.set(request);
                    done.countDown();
                    return Response.ok("served");
                },
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(1024).flip());

        var runner = Thread.ofVirtual().start(connection::run);
        try {
            // The frame loop parked on its next read: both HEADERS frames are in, the trailers are set.
            assertTrue(peer.parked.await(5, TimeUnit.SECONDS), "the frame loop read both HEADERS frames");
            gate.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS), "the handler ran after the trailers");
        } finally {
            peer.open();
            runner.join(5_000);
        }
        // A field only the header section may carry is dropped whatever its case, never delivered
        // (RFC 9110 §6.5.1, BUG-20261206-01).
        Headers trailers = captured.get().trailers();
        assertEquals(1, trailers.size());
        assertEquals("kept", headerValue(trailers, "x-trailer"));
    }

    @Test
    void aPseudoHeaderInTrailersEndsTheConnectionWithProtocolError() throws Exception {
        var gate = new CountDownLatch(1);
        byte[] requestBlock = concat(
                literal(":method", "GET"),
                literal(":scheme", "http"),
                literal(":authority", "example.com"),
                literal(":path", "/"));
        byte[] trailerBlock = literal(":path", "/late");
        var peer = new PeerChannel(concat(
                PREFACE,
                EMPTY_SETTINGS,
                headersFrame(1, FLAG_END_HEADERS, requestBlock),
                headersFrame(1, FLAG_END_HEADERS | FLAG_END_STREAM, trailerBlock)));
        var wire = new Wire();
        var connection = new Http2Connection(
                peer,
                wire,
                new ConnectionInfo(0, null, null, null),
                request -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return Response.ok("served");
                },
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(1024).flip());

        var runner = Thread.ofVirtual().start(connection::run);
        try {
            assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), awaitGoawayErrorCode(wire));
        } finally {
            gate.countDown();
            peer.open();
            runner.join(5_000);
        }
    }

    // -------------------------------------------------------------------------
    // Harness
    // -------------------------------------------------------------------------

    /**
     * A peer that serves {@code bytes} and then parks: its read blocks until {@link #open()} lets the
     * connection end. Without the park the connection would end at once on the EOF of the bytes, and
     * the stream threads cancelled before they wrote their answers.
     */
    private static final class PeerChannel implements ReadableByteChannel {

        private final byte[] bytes;
        private final CountDownLatch eof = new CountDownLatch(1);
        private final CountDownLatch parked = new CountDownLatch(1);
        private int served;

        PeerChannel(byte[] bytes) {
            this.bytes = bytes;
        }

        /** Lets the connection end: the next read returns the end of the stream. */
        void open() {
            eof.countDown();
        }

        @Override
        public int read(ByteBuffer dst) throws ClosedChannelException {
            if (served >= bytes.length) {
                parked.countDown();
                try {
                    eof.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    throw new ClosedChannelException();
                }
                return -1;
            }
            int n = 0;
            while (dst.hasRemaining() && served < bytes.length) {
                dst.put(bytes[served++]);
                n++;
            }
            return n;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            open(); // a connection closing releases a parked read
        }
    }

    /**
     * The bytes the connection wrote, as a channel: every write wakes the assertions waiting on what
     * follows, so an answer written by a stream thread is seen as soon as it lands, with no clock
     * polled between the writes.
     */
    private static final class Wire implements WritableByteChannel {

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        @Override
        public int write(ByteBuffer src) {
            byte[] chunk = new byte[src.remaining()];
            src.get(chunk);
            synchronized (this) {
                buffer.write(chunk, 0, chunk.length);
                notifyAll();
            }
            return chunk.length;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // The bytes are kept for the assertions: closing the connection does not discard them.
        }

        /** Whether {@code condition} holds on the bytes written so far, within {@code timeout}. */
        boolean awaitUntil(Predicate<byte[]> condition, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (this) {
                while (!condition.test(buffer.toByteArray())) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) return false;
                    wait(TimeUnit.NANOSECONDS.toMillis(left) + 1);
                }
                return true;
            }
        }
    }

    /** Runs one request of {@code fields} and returns the status its stream is refused with, -1 on no answer. */
    private static int refusedWith(String[][] fields) throws InterruptedException {
        var block = new ByteArrayOutputStream();
        for (String[] field : fields) {
            byte[] encoded = literal(field[0], field[1]);
            block.write(encoded, 0, encoded.length);
        }
        var peer = new PeerChannel(concat(
                PREFACE, EMPTY_SETTINGS, headersFrame(1, FLAG_END_HEADERS | FLAG_END_STREAM, block.toByteArray())));
        var wire = new Wire();
        var connection = new Http2Connection(
                peer,
                wire,
                new ConnectionInfo(0, null, null, null),
                _ -> Response.ok("never served"),
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(1024).flip());

        var runner = Thread.ofVirtual().start(connection::run);
        try {
            return awaitResponseStatus(wire, 1);
        } finally {
            peer.open();
            runner.join(5_000);
        }
    }

    /** A literal field without indexing and a new name (RFC 7541 §6.2.2): raw octets, any case, any syntax. */
    private static byte[] literal(String name, String value) {
        byte[] nameBytes = name.getBytes(StandardCharsets.ISO_8859_1);
        byte[] valueBytes = value.getBytes(StandardCharsets.ISO_8859_1);
        var field = new ByteArrayOutputStream(2 + nameBytes.length + valueBytes.length);
        field.write(0x00);
        field.write(nameBytes.length);
        field.write(nameBytes, 0, nameBytes.length);
        field.write(valueBytes.length);
        field.write(valueBytes, 0, valueBytes.length);
        return field.toByteArray();
    }

    private static byte[] headersFrame(int streamId, int flags, byte[] block) {
        var frame = new ByteArrayOutputStream(9 + block.length);
        frame.write((block.length >>> 16) & 0xFF);
        frame.write((block.length >>> 8) & 0xFF);
        frame.write(block.length & 0xFF);
        frame.write(TYPE_HEADERS);
        frame.write(flags);
        frame.write((streamId >>> 24) & 0xFF);
        frame.write((streamId >>> 16) & 0xFF);
        frame.write((streamId >>> 8) & 0xFF);
        frame.write(streamId & 0xFF);
        frame.write(block, 0, block.length);
        return frame.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) {
            total += part.length;
        }
        var joined = new byte[total];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, joined, at, part.length);
            at += part.length;
        }
        return joined;
    }

    private static String headerValue(Headers headers, String name) {
        for (var entry : headers) {
            if (entry.name().equalsIgnoreCase(name)) return entry.value();
        }
        return null;
    }

    /**
     * The status of the HEADERS frame written for {@code streamId}, waited for on the wire: the
     * refusal and the response are written by the stream's own thread, which may run after the
     * frame loop parked. -1 when no answer lands within five seconds.
     */
    private static int awaitResponseStatus(Wire wire, int streamId) throws InterruptedException {
        var status = new AtomicInteger(-1);
        boolean found = wire.awaitUntil(
                bytes -> {
                    Integer s = responseStatus(bytes, streamId);
                    if (s == null) return false;
                    status.set(s);
                    return true;
                },
                5,
                TimeUnit.SECONDS);
        return found ? status.get() : -1;
    }

    /** The {@code :status} of the first HEADERS frame of {@code wire} for {@code streamId}, or {@code null}. */
    private static Integer responseStatus(byte[] wire, int streamId) {
        var buffer = ByteBuffer.wrap(wire);
        while (buffer.remaining() >= 9) {
            int length = ((buffer.get() & 0xFF) << 16) | ((buffer.get() & 0xFF) << 8) | (buffer.get() & 0xFF);
            int type = buffer.get() & 0xFF;
            buffer.get(); // flags
            int frameStreamId = buffer.getInt();
            if (length > buffer.remaining()) return null; // the frame is not fully written yet
            int payloadStart = buffer.position();
            buffer.position(payloadStart + length);
            if (type == TYPE_HEADERS && frameStreamId == streamId) {
                var status = new AtomicInteger(-1);
                try {
                    new HpackDecoder(4096, 65_536)
                            .decode(ByteBuffer.wrap(wire, payloadStart, length), (name, value) -> {
                                if (name.equals(":status")) status.set(Integer.parseInt(value));
                            });
                } catch (Http2ConnectionException _) {
                    // a block this decoder cannot read: not the response, keep scanning
                }
                if (status.get() >= 0) return status.get();
            }
        }
        return null;
    }

    /** The error code of the GOAWAY frame written, waited for on the wire, or -1. */
    private static int awaitGoawayErrorCode(Wire wire) throws InterruptedException {
        var code = new AtomicInteger(-1);
        boolean found = wire.awaitUntil(
                bytes -> {
                    int c = goawayErrorCode(bytes);
                    if (c < 0) return false;
                    code.set(c);
                    return true;
                },
                5,
                TimeUnit.SECONDS);
        return found ? code.get() : -1;
    }

    /** The error code of the GOAWAY frame written, or -1. */
    private static int goawayErrorCode(byte[] bytes) {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.remaining() >= 9) {
            int length = ((buffer.get() & 0xFF) << 16) | ((buffer.get() & 0xFF) << 8) | (buffer.get() & 0xFF);
            int type = buffer.get() & 0xFF;
            buffer.get(); // flags
            buffer.getInt(); // stream id
            if (type == TYPE_GOAWAY) {
                if (length < 8) return -1; // the payload is not fully written yet
                buffer.getInt(); // last stream id
                return buffer.getInt();
            }
            buffer.position(buffer.position() + length);
        }
        return -1;
    }
}
