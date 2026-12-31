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
package io.vidocq.jakartaee.champollion.protobuf;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The stream decoder takes memory as the bytes arrive, not as a length declares them, and stops at a total size
 * limit; a declared length can never move a limit backwards (BUG-20261209-123).
 */
class StreamDecoderMemoryTest {

    /** A declared length of 48 MiB, under the default size limit: a varint of four bytes. */
    private static final int DECLARED = 48 << 20;

    @SuppressWarnings("ArrayRecordComponent") // a bytes field is a byte[]; the record is never compared
    @ProtobufMessage
    public record Blob(@ProtobufField(number = 1, type = FieldType.BYTES) byte[] data) {}

    @SuppressWarnings("ArrayRecordComponent")
    @ProtobufMessage
    public record KeepsUnknown(
            @ProtobufField(number = 1, type = FieldType.BYTES) byte[] data,
            UnknownFieldSet unknownFields) implements Message {}

    @ProtobufMessage
    public record Inner(@ProtobufField(number = 1, type = FieldType.INT32) int value) {}

    @ProtobufMessage
    public record Wrapper(
            @ProtobufField(number = 1, type = FieldType.MESSAGE) Inner inner,
            @ProtobufField(number = 2, type = FieldType.INT32) int flag) {}

    private static final Parser<Blob> BLOBS = Protobuf.parser(Blob.class);
    private static final Parser<Wrapper> WRAPPERS = Protobuf.parser(Wrapper.class);

    /** The tag of a length-delimited {@code field}, then a length of {@code length}, and nothing after. */
    private static byte[] header(int field, int length) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeTag(field, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        out.writeRawVarint32(length);
        out.flush();
        return bytes.toByteArray();
    }

    @Test
    void a_declared_length_without_its_bytes_allocates_nothing_from_a_stream() throws IOException {
        byte[] known = header(1, DECLARED);
        byte[] unknown = header(9, DECLARED);
        assertEquals(5, known.length);
        for (int i = 0; i < 3; i++) {
            assertThrows(MalformedProtobufException.class, () -> parse(Blob.class, known));
        }
        long allocated = allocatedBy(() -> {
            assertThrows(MalformedProtobufException.class, () -> parse(Blob.class, known));
            assertThrows(MalformedProtobufException.class, () -> parse(Blob.class, unknown));
            assertThrows(MalformedProtobufException.class, () -> parse(KeepsUnknown.class, unknown));
            assertThrows(MalformedProtobufException.class, () -> parse(KeepsUnknown.class, known));
        });
        // Allocating the declared length took 48 MiB per parse.
        assertTrue(allocated < 1 << 20, "four truncated 5-byte messages allocated " + allocated + " bytes");
    }

    @Test
    void a_large_value_still_reads_from_a_stream_near_its_size() throws IOException {
        byte[] data = new byte[(3 << 20) + 17];
        Arrays.fill(data, (byte) 5);
        data[data.length - 1] = 9;
        byte[] bytes = Protobuf.toByteArray(new Blob(data));
        for (int i = 0; i < 3; i++) parse(Blob.class, bytes);
        long allocated = allocatedBy(() -> assertArrayEquals(data, parse(Blob.class, bytes).data()));
        assertTrue(allocated < 3L * data.length, "reading " + data.length + " bytes allocated " + allocated);

        KeepsUnknown unknown = Protobuf.parser(KeepsUnknown.class)
                .parseFrom(new ByteArrayInputStream(withFieldNumber(bytes, 9)));
        assertArrayEquals(data, unknown.unknownFields().get(9).lengthDelimited().getFirst());
    }

    @Test
    void a_stream_past_its_size_limit_is_refused_before_the_value_is_read() throws IOException {
        // The default limit: a header declaring more than it is refused at once, wherever the bytes would come from.
        InputStream past = endless(header(1, CodedInputStream.DEFAULT_SIZE_LIMIT));
        MalformedProtobufException e = assertThrows(MalformedProtobufException.class, () -> BLOBS.parseFrom(past));
        assertTrue(e.getMessage().contains("size limit"), e.getMessage());

        byte[] bytes = Protobuf.toByteArray(new Blob(new byte[2000]));
        CodedInputStream small = CodedInputStream.newInstance(new ByteArrayInputStream(bytes), 64);
        assertEquals(CodedInputStream.DEFAULT_SIZE_LIMIT, small.setSizeLimit(1000));
        MalformedProtobufException limited = assertThrows(MalformedProtobufException.class,
                () -> BLOBS.parseFrom(small));
        assertTrue(limited.getMessage().contains("size limit"), limited.getMessage());

        CodedInputStream raised = CodedInputStream.newInstance(new ByteArrayInputStream(bytes), 64);
        raised.setSizeLimit(bytes.length);
        assertEquals(2000, Protobuf.parser(Blob.class).parseFrom(raised).data().length);
    }

    @Test
    void the_size_limit_counts_every_byte_read() throws IOException {
        // Many small fields add up: the limit is on the stream, not on one value.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        for (int i = 0; i < 100; i++) out.writeInt32(2, 1);
        out.flush();
        CodedInputStream in = CodedInputStream.newInstance(new ByteArrayInputStream(bytes.toByteArray()));
        in.setSizeLimit(150);
        assertThrows(MalformedProtobufException.class, () -> WRAPPERS.parseFrom(in));
    }

    @Test
    void a_length_that_overflows_the_position_is_truncated_not_an_empty_message() throws IOException {
        // flag = 1, then field 1 declaring a length that, added to the position, passes Integer.MAX_VALUE; the
        // bytes after it are a whole message of their own (flag = 2). Read as an empty field 1, they would set flag.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeInt32(2, 1);
        for (int i = 0; i < 4; i++) out.writeInt32(2, 1);
        out.writeTag(1, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        out.writeRawVarint32(Integer.MAX_VALUE - 4);
        out.writeInt32(2, 2);
        out.flush();
        byte[] smuggling = bytes.toByteArray();
        assertThrows(MalformedProtobufException.class, () -> WRAPPERS.parseFrom(smuggling));
        InputStream stream = new ByteArrayInputStream(smuggling);
        assertThrows(MalformedProtobufException.class, () -> WRAPPERS.parseFrom(stream));
    }

    @Test
    void reset_size_counter_restarts_the_count_between_messages() throws IOException {
        // Three messages of 600 bytes through one decoder limited to 1000: each fits, all of them do not.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        byte[] message = Protobuf.toByteArray(new Blob(new byte[595]));
        for (int i = 0; i < 3; i++) {
            out.writeRawVarint32(message.length);
            out.writeRawBytes(message, 0, message.length);
        }
        out.flush();
        byte[] stream = bytes.toByteArray();

        CodedInputStream reset = CodedInputStream.newInstance(new ByteArrayInputStream(stream), 64);
        reset.setSizeLimit(1000);
        for (int i = 0; i < 3; i++) {
            reset.resetSizeCounter();
            assertEquals(595, readDelimited(reset).data().length);
        }
        assertTrue(reset.isAtEnd());

        CodedInputStream counted = CodedInputStream.newInstance(new ByteArrayInputStream(stream), 64);
        counted.setSizeLimit(1000);
        readDelimited(counted);
        MalformedProtobufException e = assertThrows(MalformedProtobufException.class, () -> readDelimited(counted));
        assertTrue(e.getMessage().contains("size limit"), e.getMessage());
    }

    @Test
    void reset_size_counter_is_refused_inside_a_pushed_limit() throws IOException {
        CodedInputStream in = CodedInputStream.newInstance(new ByteArrayInputStream(new byte[10]));
        int old = in.pushLimit(5);
        assertThrows(IllegalStateException.class, in::resetSizeCounter);
        in.popLimit(old);
        in.resetSizeCounter();
        assertEquals(Integer.MAX_VALUE, in.getBytesUntilLimit());
        // An array is bounded by its own length: nothing to reset.
        CodedInputStream array = CodedInputStream.newInstance(new byte[4]);
        array.resetSizeCounter();
        assertEquals(0, array.readRawByte());
    }

    @Test
    void an_array_slice_past_the_array_is_refused_even_when_the_sum_overflows() throws IOException {
        byte[] data = new byte[10];
        assertThrows(IndexOutOfBoundsException.class,
                () -> CodedInputStream.newInstance(data, 5, Integer.MAX_VALUE));
        assertThrows(IndexOutOfBoundsException.class, () -> CodedInputStream.newInstance(data, 5, 6));
        assertThrows(IndexOutOfBoundsException.class, () -> CodedInputStream.newInstance(data, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> CodedInputStream.newInstance(data, 2, -1));
        assertThrows(IndexOutOfBoundsException.class, () -> CodedInputStream.newInstance(data, 11, 0));
        assertTrue(CodedInputStream.newInstance(data, 10, 0).isAtEnd());
    }

    private static Blob readDelimited(CodedInputStream in) throws IOException {
        int old = in.pushLimit(in.readRawVarint32());
        try {
            return Protobuf.parser(Blob.class).parseFrom(in);
        } finally {
            in.popLimit(old);
        }
    }

    @Test
    void set_size_limit_refuses_a_negative_limit() {
        CodedInputStream in = CodedInputStream.newInstance(new ByteArrayInputStream(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> in.setSizeLimit(-1));
    }

    private static <T> T parse(Class<T> type, byte[] bytes) throws IOException {
        return Protobuf.parser(type).parseFrom(new ByteArrayInputStream(bytes));
    }

    /** {@code bytes}, one field of number 1, as field {@code number} (both tags fit one byte). */
    private static byte[] withFieldNumber(byte[] bytes, int number) {
        byte[] copy = bytes.clone();
        copy[0] = (byte) WireFormat.makeTag(number, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        return copy;
    }

    /** {@code head}, then zero bytes for ever. */
    private static InputStream endless(byte[] head) {
        return new InputStream() {
            private int position;

            @Override
            public int read() {
                return position < head.length ? head[position++] & 0xFF : 0;
            }

            @Override
            public int read(byte[] into, int offset, int length) {
                java.util.Objects.checkFromIndexSize(offset, length, into.length);
                for (int i = 0; i < length; i++) into[offset + i] = (byte) read();
                return length;
            }
        };
    }

    /** Bytes the current thread allocates in {@code call}; reflection, as the module reads no management module. */
    private static long allocatedBy(ThrowingRunnable call) {
        try {
            Object threads = Class.forName("java.lang.management.ManagementFactory")
                    .getMethod("getThreadMXBean").invoke(null);
            Method allocated = Class.forName("com.sun.management.ThreadMXBean")
                    .getMethod("getCurrentThreadAllocatedBytes");
            long before = (Long) allocated.invoke(threads);
            try {
                call.run();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return (Long) allocated.invoke(threads) - before;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("com.sun.management.ThreadMXBean is not available", e);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws IOException;
    }
}
