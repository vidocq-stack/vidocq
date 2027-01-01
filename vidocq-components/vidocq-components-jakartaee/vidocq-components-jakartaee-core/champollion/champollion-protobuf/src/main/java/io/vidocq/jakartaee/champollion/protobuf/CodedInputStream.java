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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Decodes Protocol Buffers primitives from a {@code byte[]} or an {@link InputStream}.
 *
 * <p>Spec : <a href="https://protobuf.dev/programming-guides/encoding/">Protocol Buffers Encoding</a>.</p>
 *
 * <p>Pull parser tag by tag: {@link #readTag()} returns 0 when the input is
 * exhausted. The caller loops and dispatches according to {@link WireFormat#getTagWireType(int)},
 * et appelle {@link #skipField(int)} pour les champs inconnus (forward-compat
 * required by Edition 2023).</p>
 */
public abstract sealed class CodedInputStream {

    /** Default recursion limit for embedded messages — stack overflow protection. */
    public static final int DEFAULT_RECURSION_LIMIT = 100;

    /**
     * Default limit on the bytes a decoder over an {@link InputStream} reads in all: 64 MiB, the default of
     * protobuf-java before it lifted it. {@link #setSizeLimit(int)} changes it for one stream, the system property
     * {@value #SIZE_LIMIT_PROPERTY} for every stream created after it is set.
     */
    public static final int DEFAULT_SIZE_LIMIT = 64 << 20;

    /**
     * System property naming the size limit of a decoder over an {@link InputStream} when it is created, as a positive
     * decimal integer; any other value is ignored.
     */
    public static final String SIZE_LIMIT_PROPERTY = "io.vidocq.champollion.protobuf.maxStreamSize";

    int recursionDepth = 0;
    int recursionLimit = DEFAULT_RECURSION_LIMIT;
    int sizeLimit = DEFAULT_SIZE_LIMIT;
    int lastTag = 0;

    public static CodedInputStream newInstance(byte[] data) {
        Objects.requireNonNull(data, "data");
        return new ArrayDecoder(data, 0, data.length);
    }

    public static CodedInputStream newInstance(byte[] data, int offset, int length) {
        Objects.requireNonNull(data, "data");
        // Compared with what is left, never summed: offset + length wrapped past Integer.MAX_VALUE and passed.
        if (offset < 0 || length < 0 || offset > data.length || length > data.length - offset) {
            throw new IndexOutOfBoundsException(
                    "data.length=" + data.length + ", offset=" + offset + ", length=" + length);
        }
        return new ArrayDecoder(data, offset, length);
    }

    public static CodedInputStream newInstance(InputStream in) {
        Objects.requireNonNull(in, "in");
        return new StreamDecoder(in, 4096);
    }

    public static CodedInputStream newInstance(InputStream in, int bufferSize) {
        Objects.requireNonNull(in, "in");
        if (bufferSize <= 0) {
            throw new IllegalArgumentException("bufferSize must be > 0");
        }
        return new StreamDecoder(in, bufferSize);
    }

    // ------------------------------------------------------------------ Configuration

    public int setRecursionLimit(int newLimit) {
        if (newLimit < 0) {
            throw new IllegalArgumentException("recursionLimit must be >= 0");
        }
        int old = recursionLimit;
        recursionLimit = newLimit;
        return old;
    }

    /**
     * Sets the most bytes a decoder over an {@link InputStream} reads in all, {@link #DEFAULT_SIZE_LIMIT} unless the
     * property {@value #SIZE_LIMIT_PROPERTY} said otherwise when it was created; returns the previous limit. A value
     * whose declared length passes it is refused before any of its bytes is read. A decoder over an array is bounded
     * by its array, and ignores this limit.
     *
     * @throws IllegalArgumentException if {@code newLimit} is negative
     */
    public int setSizeLimit(int newLimit) {
        if (newLimit < 0) {
            throw new IllegalArgumentException("sizeLimit must be >= 0");
        }
        int old = sizeLimit;
        sizeLimit = newLimit;
        return old;
    }

    /**
     * Restarts the count of bytes {@link #setSizeLimit(int)} bounds, from the current position: a caller that reads
     * many messages through one decoder over an {@link InputStream} calls it before each, as with protobuf-java. A
     * decoder over an array counts nothing.
     *
     * @throws IllegalStateException if a limit is pushed: it is measured from where the count started
     */
    public void resetSizeCounter() {
        // A decoder over an array is bounded by its array.
    }

    // ------------------------------------------------------------------ Sub-stream limit

    /**
     * Temporarily reduces the read limit to {@code byteLimit} bytes
     * partir de la position courante. Utile pour parser un embedded message
     * (wire type LEN) ou un payload packed sans allouer un sous-buffer.
     *
     * <p>L'appelant doit appairer chaque {@code pushLimit} avec un {@link #popLimit(int)}
     * passing the returned value back — try/finally pattern recommended.</p>
     */
    public abstract int pushLimit(int byteLimit) throws IOException;

    /** Restores the previous limit. */
    public abstract void popLimit(int oldLimit);

    /**
     * Nombre d'octets encore lisibles avant d'atteindre la limite courante.
     * Returns {@code Integer.MAX_VALUE} if no limit has been pushed.
     */
    public abstract int getBytesUntilLimit();

    // ------------------------------------------------------------------ Tag

    /**
     * Reads the next tag from the stream. Returns 0 if the stream is exhausted (end
     * normale de message). Retourne aussi 0 si le wire type lu est END_GROUP
     * (le caller saura distinguer via le contexte du parser de groupe).
     */
    public final int readTag() throws IOException {
        if (isAtEnd()) {
            lastTag = 0;
            return 0;
        }
        // Tag varint strict : max 5 octets (un tag = (field<<3)|wireType ∈ [0, 0xFFFFFFFF]).
        // Beyond that = overlong → MalformedProtobufException (spec encoding §tag).
        int tag = 0;
        int shift = 0;
        for (int i = 0; i < 5; i++) {
            byte b = readRawByte();
            // 5th byte: only the 4 low bits can be used to stay
            // within the int32 range (32 - 28 = 4 bits). Beyond that = field_number too high.
            if (i == 4 && (b & 0xF0) != 0) {
                throw new MalformedProtobufException(
                        "Protocol message contained a tag varint > 32 bits.");
            }
            tag |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                // Fin du varint avant 5 octets. Validation tag.
                lastTag = checkTag(tag);
                return tag;
            }
            shift += 7;
        }
        // 5 bytes read, MSB still 1 → overlong tag varint.
        throw MalformedProtobufException.malformedVarint();
    }

    /** Validates a decoded tag (field number and wire type); returns it unchanged. */
    private static int checkTag(int tag) throws MalformedProtobufException {
        if (tag == 0) {
            throw new MalformedProtobufException(
                    "Protocol message contained an invalid tag (zero).");
        }
        int fieldNumber = WireFormat.getTagFieldNumber(tag);
        if (fieldNumber == 0) {
            throw new MalformedProtobufException(
                    "Protocol message contained an invalid tag (zero field number).");
        }
        if (fieldNumber > WireFormat.MAX_FIELD_NUMBER) {
            throw new MalformedProtobufException(
                    "Protocol message contained an invalid field number: " + fieldNumber
                            + " (max " + WireFormat.MAX_FIELD_NUMBER + ").");
        }
        int wireType = WireFormat.getTagWireType(tag);
        // Wire types 6 and 7 are reserved, never emitted (spec encoding §wire-types).
        if (wireType == 6 || wireType == 7) {
            throw MalformedProtobufException.invalidWireType(wireType);
        }
        return tag;
    }

    /**
     * Verifies that the last read tag matches the expected value.
     * Useful at the end of group parsing (END_GROUP expected).
     */
    public final void checkLastTagWas(int expected) throws MalformedProtobufException {
        if (lastTag != expected) {
            throw new MalformedProtobufException(
                    "Protocol message end-group tag did not match expected tag.");
        }
    }

    // ------------------------------------------------------------------ Varints

    public abstract int readRawVarint32() throws IOException;

    public abstract long readRawVarint64() throws IOException;

    public abstract int readRawLittleEndian32() throws IOException;

    public abstract long readRawLittleEndian64() throws IOException;

    public abstract byte readRawByte() throws IOException;

    public abstract byte[] readRawBytes(int size) throws IOException;

    public abstract void skipRawBytes(int size) throws IOException;

    /** {@code true} si le flux n'a plus d'octets disponibles. */
    public abstract boolean isAtEnd() throws IOException;

    // ------------------------------------------------------------------ Zigzag

    /** {@code (n >>> 1) ^ -(n & 1)} — spec §1 ZigZag Encoding. */
    public static int decodeZigZag32(int n) {
        return (n >>> 1) ^ -(n & 1);
    }

    public static long decodeZigZag64(long n) {
        return (n >>> 1) ^ -(n & 1L);
    }

    // ------------------------------------------------------------------ Typed scalars

    public final int readInt32() throws IOException {
        return (int) readRawVarint64();
    }

    public final int readUInt32() throws IOException {
        return readRawVarint32();
    }

    public final int readSInt32() throws IOException {
        return decodeZigZag32(readRawVarint32());
    }

    public final long readInt64() throws IOException {
        return readRawVarint64();
    }

    public final long readUInt64() throws IOException {
        return readRawVarint64();
    }

    public final long readSInt64() throws IOException {
        return decodeZigZag64(readRawVarint64());
    }

    public final int readFixed32() throws IOException {
        return readRawLittleEndian32();
    }

    public final int readSFixed32() throws IOException {
        return readRawLittleEndian32();
    }

    public final float readFloat() throws IOException {
        return Float.intBitsToFloat(readRawLittleEndian32());
    }

    public final long readFixed64() throws IOException {
        return readRawLittleEndian64();
    }

    public final long readSFixed64() throws IOException {
        return readRawLittleEndian64();
    }

    public final double readDouble() throws IOException {
        return Double.longBitsToDouble(readRawLittleEndian64());
    }

    public final boolean readBool() throws IOException {
        return readRawVarint64() != 0L;
    }

    public final int readEnum() throws IOException {
        return readInt32();
    }

    public final byte[] readBytes() throws IOException {
        int size = readRawVarint32();
        if (size < 0) {
            throw MalformedProtobufException.negativeSize();
        }
        return readRawBytes(size);
    }

    public final String readString() throws IOException {
        int size = readRawVarint32();
        if (size < 0) {
            throw MalformedProtobufException.negativeSize();
        }
        byte[] bytes = readRawBytes(size);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Reads a {@code length-delimited} string with strict UTF-8 validation —
     * {@code Utf8Validation.VERIFY} behavior in Edition 2023 (proto3 by default).
     *
     * <p>Any malformed sequence (invalid continuation, overlong encoding, surrogate encoded as
     * 3 bytes, etc. see RFC 3629 §3) throws {@link MalformedProtobufException}
     * instead of a silent {@code U+FFFD}.</p>
     */
    public final String readStringRequireUtf8() throws IOException {
        int size = readRawVarint32();
        if (size < 0) {
            throw MalformedProtobufException.negativeSize();
        }
        byte[] bytes = readRawBytes(size);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw MalformedProtobufException.invalidUtf8(e);
        }
    }

    // ------------------------------------------------------------------ Skip

    /**
     * Skips the field corresponding to the already read {@code tag}. Stores the tag byte
     * et le payload comme « unknown field » si {@code unknownFields} est non null
     * (forward compatibility required by Edition 2023 §"Unknown Fields").
     */
    public final boolean skipField(int tag) throws IOException {
        return skipField(tag, null);
    }

    public final boolean skipField(int tag, UnknownFieldRecorder unknownFields) throws IOException {
        int wireType = WireFormat.getTagWireType(tag);
        switch (wireType) {
            case WireFormat.WIRETYPE_VARINT -> {
                long value = readRawVarint64();
                if (unknownFields != null) unknownFields.recordVarint(WireFormat.getTagFieldNumber(tag), value);
                return true;
            }
            case WireFormat.WIRETYPE_FIXED64 -> {
                long value = readRawLittleEndian64();
                if (unknownFields != null) unknownFields.recordFixed64(WireFormat.getTagFieldNumber(tag), value);
                return true;
            }
            case WireFormat.WIRETYPE_LENGTH_DELIMITED -> {
                int size = readRawVarint32();
                if (size < 0) throw MalformedProtobufException.negativeSize();
                if (unknownFields == null) {
                    skipRawBytes(size);
                } else {
                    unknownFields.recordLengthDelimited(WireFormat.getTagFieldNumber(tag), readRawBytes(size));
                }
                return true;
            }
            case WireFormat.WIRETYPE_FIXED32 -> {
                int value = readRawLittleEndian32();
                if (unknownFields != null) unknownFields.recordFixed32(WireFormat.getTagFieldNumber(tag), value);
                return true;
            }
            case WireFormat.WIRETYPE_START_GROUP -> {
                skipGroup(WireFormat.getTagFieldNumber(tag), unknownFields);
                return true;
            }
            // Standalone END_GROUP (without a matching START_GROUP) = malformed wire.
            case WireFormat.WIRETYPE_END_GROUP -> throw new MalformedProtobufException(
                    "Protocol message contained an unexpected END_GROUP tag.");
            default -> throw MalformedProtobufException.invalidWireType(wireType);
        }
    }

    /**
     * Skips a group up to its matching END_GROUP tag, the groups nested in it included, without recursion. Each
     * open group counts as one level against the recursion limit, after the messages that hold it: a group is an
     * embedded message on the wire (BUG-20261205-88). The recorder gets the group as one entry of its own field
     * number, its content re-encoded: the fields inside it are not fields of the message.
     */
    private void skipGroup(int fieldNumber, UnknownFieldRecorder unknownFields) throws IOException {
        if (unknownFields == null) {
            skipGroupContent(fieldNumber, null);
            return;
        }
        if (groupBytes == null) groupBytes = new ByteArrayOutputStream();
        // The encoder buffers what it copies: one a failed group left bytes in is dropped, not flushed in front of the
        // content of the next group.
        if (groupEncoder == null) groupEncoder = CodedOutputStream.newInstance(groupBytes, GROUP_BUFFER_SIZE);
        groupBytes.reset();
        boolean read = false;
        try {
            skipGroupContent(fieldNumber, groupEncoder);
            groupEncoder.flush();
            read = true;
        } finally {
            if (!read) groupEncoder = null;
        }
        byte[] recorded = groupBytes.toByteArray();
        if (unknownFields instanceof UnknownFieldSet.Builder builder) {
            // Balanced already: read here, field by field. The public recordGroup checks it again.
            builder.recordReadGroup(fieldNumber, recorded);
        } else {
            unknownFields.recordGroup(fieldNumber, recorded);
        }
    }

    private static final int GROUP_BUFFER_SIZE = 64;

    /**
     * Where a recorded group is re-encoded: one pair for the whole stream, as groups are skipped one at a time, so a
     * group costs what it holds and not a buffer of its own.
     */
    private ByteArrayOutputStream groupBytes;

    private CodedOutputStream groupEncoder;

    /** Reads up to the END_GROUP of {@code fieldNumber}, writing what it reads to {@code content} if not null. */
    private void skipGroupContent(int fieldNumber, CodedOutputStream content) throws IOException {
        OpenGroups open = new OpenGroups(fieldNumber);
        checkGroupDepth(open.size());
        for (int tag = readGroupTag(); !open.closedBy(tag); tag = readGroupTag()) {
            int wireType = WireFormat.getTagWireType(tag);
            if (wireType == WireFormat.WIRETYPE_START_GROUP) {
                open.push(WireFormat.getTagFieldNumber(tag));
                checkGroupDepth(open.size());
            }
            copyField(tag, wireType, content);
        }
    }

    /** The next tag inside a group, which the end of the input cannot end. */
    private int readGroupTag() throws IOException {
        int tag = readTag();
        if (tag == 0) {
            throw new MalformedProtobufException("Protocol message group is truncated.");
        }
        return tag;
    }

    /** The field numbers of the groups open while one is skipped, the outermost first. */
    private static final class OpenGroups {
        private int[] numbers = new int[8];
        private int size;

        OpenGroups(int outermost) {
            numbers[size++] = outermost;
        }

        int size() {
            return size;
        }

        void push(int fieldNumber) {
            if (size == numbers.length) numbers = Arrays.copyOf(numbers, size * 2);
            numbers[size++] = fieldNumber;
        }

        /**
         * Whether {@code tag} closes the outermost group. An END_GROUP tag must close the innermost open group,
         * which it pops; any other tag closes none.
         */
        boolean closedBy(int tag) throws MalformedProtobufException {
            if (WireFormat.getTagWireType(tag) != WireFormat.WIRETYPE_END_GROUP) return false;
            if (WireFormat.getTagFieldNumber(tag) != numbers[size - 1]) {
                throw new MalformedProtobufException("Protocol message END_GROUP tag did not match SGROUP tag.");
            }
            return --size == 0;
        }
    }

    /** Refuses {@code groups} open groups on top of the messages being read past the recursion limit. */
    private void checkGroupDepth(int groups) throws MalformedProtobufException {
        if (recursionDepth + groups > recursionLimit) {
            throw MalformedProtobufException.recursionLimitExceeded();
        }
    }

    /** Reads the payload of a field inside a group, and writes the tag and payload to {@code out} if not null. */
    private void copyField(int tag, int wireType, CodedOutputStream out) throws IOException {
        if (out != null) out.writeRawVarint32(tag);
        switch (wireType) {
            case WireFormat.WIRETYPE_VARINT -> {
                long value = readRawVarint64();
                if (out != null) out.writeRawVarint64(value);
            }
            case WireFormat.WIRETYPE_FIXED64 -> {
                long value = readRawLittleEndian64();
                if (out != null) out.writeRawLittleEndian64(value);
            }
            case WireFormat.WIRETYPE_LENGTH_DELIMITED -> {
                int size = readRawVarint32();
                if (size < 0) throw MalformedProtobufException.negativeSize();
                if (out == null) {
                    skipRawBytes(size);
                } else {
                    out.writeRawVarint32(size);
                    out.writeRawBytes(readRawBytes(size), 0, size);
                }
            }
            case WireFormat.WIRETYPE_FIXED32 -> {
                int value = readRawLittleEndian32();
                if (out != null) out.writeRawLittleEndian32(value);
            }
            case WireFormat.WIRETYPE_START_GROUP, WireFormat.WIRETYPE_END_GROUP -> {
                // The tag alone: the loop of skipGroup tracks the nesting.
            }
            default -> throw MalformedProtobufException.invalidWireType(wireType);
        }
    }

    // ------------------------------------------------------------------ Recursion limit (embedded messages)

    /**
     * Increments recursion depth; throws {@link MalformedProtobufException}
     * if the limit is exceeded. Call before any {@code readMessage}.
     */
    public final void incrementRecursionDepth() throws MalformedProtobufException {
        if (++recursionDepth > recursionLimit) {
            throw MalformedProtobufException.recursionLimitExceeded();
        }
    }

    public final void decrementRecursionDepth() {
        --recursionDepth;
    }

    // ================================================================== Impls

    static final class ArrayDecoder extends CodedInputStream {
        private final byte[] buffer;
        private final int hardLimit;
        private int limit;
        private int position;

        ArrayDecoder(byte[] buffer, int offset, int length) {
            this.buffer = buffer;
            this.hardLimit = offset + length;
            this.limit = offset + length;
            this.position = offset;
        }

        @Override
        public boolean isAtEnd() {
            return position >= limit;
        }

        @Override
        public int pushLimit(int byteLimit) throws IOException {
            if (byteLimit < 0) throw MalformedProtobufException.negativeSize();
            // Compared with what is left, never added to the position first: a length near Integer.MAX_VALUE
            // wrapped the sum, set a negative limit, and the embedded message read as empty (BUG-20261209-123).
            if (byteLimit > limit - position) throw MalformedProtobufException.truncated();
            int old = limit;
            limit = position + byteLimit;
            return old;
        }

        @Override
        public void popLimit(int oldLimit) {
            limit = oldLimit;
        }

        @Override
        public int getBytesUntilLimit() {
            if (limit == hardLimit) return Integer.MAX_VALUE;
            return limit - position;
        }

        @Override
        public byte readRawByte() throws IOException {
            if (position >= limit) throw MalformedProtobufException.truncated();
            return buffer[position++];
        }

        @Override
        public byte[] readRawBytes(int size) throws IOException {
            if (size < 0) throw MalformedProtobufException.negativeSize();
            if (size == 0) return EMPTY_BYTES;
            if (limit - position < size) throw MalformedProtobufException.truncated();
            byte[] out = new byte[size];
            System.arraycopy(buffer, position, out, 0, size);
            position += size;
            return out;
        }

        @Override
        public void skipRawBytes(int size) throws IOException {
            if (size < 0) throw MalformedProtobufException.negativeSize();
            if (limit - position < size) throw MalformedProtobufException.truncated();
            position += size;
        }

        @Override
        public int readRawVarint32() throws IOException {
            // Fast path: one byte, MSB at 0.
            int p = position;
            if (limit == p) throw MalformedProtobufException.truncated();
            int x = buffer[p++];
            if (x >= 0) {
                position = p;
                return x;
            } else if (limit - p < 9) {
                position = p - 1;
                return (int) slowReadRawVarint64();
            }
            // Unrolled slow path over at most 5 bytes for an int32 varint.
            int y;
            if ((y = buffer[p++]) >= 0) {
                x ^= (y << 7);
                x ^= (~0 << 7);
            } else {
                x ^= (y << 7);
                if ((y = buffer[p++]) >= 0) {
                    x ^= (y << 14);
                    x ^= (~0 << 7) ^ (~0 << 14);
                } else {
                    x ^= (y << 14);
                    if ((y = buffer[p++]) >= 0) {
                        x ^= (y << 21);
                        x ^= (~0 << 7) ^ (~0 << 14) ^ (~0 << 21);
                    } else {
                        x ^= (y << 21);
                        y = buffer[p++];
                        x ^= (y << 28);
                        x ^= (~0 << 7) ^ (~0 << 14) ^ (~0 << 21) ^ (~0 << 28);
                        p = skipSignExtension(p, y);
                    }
                }
            }
            position = p;
            return x;
        }

        /**
         * Skips the sign-extension bytes of a negative int32 encoded on 10 bytes: when the 5th
         * byte continues the varint, the 5 bytes after it carry no value and must end it.
         */
        private int skipSignExtension(int p, int fifthByte) throws IOException {
            if (fifthByte >= 0) return p;
            for (int i = 0; i < 5; i++) {
                if (buffer[p++] >= 0) return p;
            }
            throw MalformedProtobufException.malformedVarint();
        }

        @Override
        public long readRawVarint64() throws IOException {
            return slowReadRawVarint64();
        }

        private long slowReadRawVarint64() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (position >= limit) throw MalformedProtobufException.truncated();
                byte b = buffer[position++];
                result |= ((long) (b & 0x7F)) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw MalformedProtobufException.malformedVarint();
        }

        @Override
        public int readRawLittleEndian32() throws IOException {
            if (limit - position < 4) throw MalformedProtobufException.truncated();
            int b1 = buffer[position++] & 0xFF;
            int b2 = buffer[position++] & 0xFF;
            int b3 = buffer[position++] & 0xFF;
            int b4 = buffer[position++] & 0xFF;
            return b1 | (b2 << 8) | (b3 << 16) | (b4 << 24);
        }

        @Override
        public long readRawLittleEndian64() throws IOException {
            if (limit - position < 8) throw MalformedProtobufException.truncated();
            long b1 = buffer[position++] & 0xFFL;
            long b2 = buffer[position++] & 0xFFL;
            long b3 = buffer[position++] & 0xFFL;
            long b4 = buffer[position++] & 0xFFL;
            long b5 = buffer[position++] & 0xFFL;
            long b6 = buffer[position++] & 0xFFL;
            long b7 = buffer[position++] & 0xFFL;
            long b8 = buffer[position++] & 0xFFL;
            return b1 | (b2 << 8) | (b3 << 16) | (b4 << 24)
                    | (b5 << 32) | (b6 << 40) | (b7 << 48) | (b8 << 56);
        }
    }

    /**
     * Reads from an {@link InputStream}, which cannot tell how many bytes it holds: a declared length is checked
     * against the limits only, and a value longer than the buffer is read in chunks, so that memory grows with the
     * bytes received, not with the length a peer declares. The bytes read in all are bounded by
     * {@link #setSizeLimit(int)} (BUG-20261209-123).
     */
    static final class StreamDecoder extends CodedInputStream {
        /** The chunk a value longer than the buffer is read by, straight from the stream. */
        private static final int CHUNK_SIZE = 4096;

        private final InputStream in;
        private final byte[] buffer;
        private int bufferPos;
        private int bufferSize;
        private boolean eof;
        private int totalBytesRetired = 0;
        private int currentLimit = Integer.MAX_VALUE;
        // Counted apart: a pushed limit can end at Integer.MAX_VALUE, the value currentLimit has without one.
        private int pushedLimits;

        StreamDecoder(InputStream in, int bufferSize) {
            this.in = in;
            this.buffer = new byte[bufferSize];
            this.bufferPos = 0;
            this.bufferSize = 0;
            this.sizeLimit = configuredSizeLimit();
        }

        /** The size limit {@value #SIZE_LIMIT_PROPERTY} names, if it is a positive decimal integer. */
        private static int configuredSizeLimit() {
            String text = System.getProperty(SIZE_LIMIT_PROPERTY);
            if (text == null) return DEFAULT_SIZE_LIMIT;
            try {
                int value = Integer.parseInt(text.strip());
                return value > 0 ? value : DEFAULT_SIZE_LIMIT;
            } catch (NumberFormatException _) {
                return DEFAULT_SIZE_LIMIT;
            }
        }

        private int totalBytesRead() {
            return totalBytesRetired + bufferPos;
        }

        /**
         * Reads the next bytes into the buffer, up to the current limit; {@code false} at the end of the stream or of
         * the limit. Past the size limit, one byte is read to tell the end of the stream from a stream too large.
         */
        private boolean refill() throws IOException {
            if (eof) return false;
            // Before refilling, archive the fully consumed buffer.
            totalBytesRetired += bufferSize;
            bufferPos = 0;
            bufferSize = 0;
            // Do not read past the current limit. In long: after resetSizeCounter, totalBytesRetired is negative.
            long remainingBeforeLimit = (long) currentLimit - totalBytesRetired;
            if (remainingBeforeLimit <= 0) return false;
            long remainingBeforeSizeLimit = (long) sizeLimit - totalBytesRetired;
            // At least one byte, past the size limit too: it tells the end of the stream from a stream too large.
            int toRead = Math.clamp(remainingBeforeSizeLimit, 1, (int) Math.min(buffer.length, remainingBeforeLimit));
            int read = in.read(buffer, 0, toRead);
            if (read <= 0) {
                eof = true;
                return false;
            }
            if (remainingBeforeSizeLimit <= 0) throw MalformedProtobufException.sizeLimitExceeded(sizeLimit);
            bufferSize = read;
            return true;
        }

        /** Refuses {@code size} more bytes past the current limit or the size limit, before any is read. */
        private void checkReadable(int size) throws MalformedProtobufException {
            if (size < 0) throw MalformedProtobufException.negativeSize();
            if (size > sizeLimit - totalBytesRead()) throw MalformedProtobufException.sizeLimitExceeded(sizeLimit);
            if (size > currentLimit - totalBytesRead()) throw MalformedProtobufException.truncated();
        }

        @Override
        public boolean isAtEnd() throws IOException {
            if (totalBytesRead() >= currentLimit) return true;
            if (bufferPos < bufferSize || refill()) return false;
            // The stream ended: inside a pushed limit, what the length announced is missing.
            if (pushedLimits > 0) throw MalformedProtobufException.truncated();
            return true;
        }

        /**
         * Counts from the current position: the bytes consumed so far no longer count against the size limit, those
         * buffered after it still do. Only between messages: a pushed limit is measured from where the count started.
         */
        @Override
        public void resetSizeCounter() {
            if (currentLimit != Integer.MAX_VALUE) {
                throw new IllegalStateException("resetSizeCounter() inside a pushed limit");
            }
            totalBytesRetired = -bufferPos;
        }

        @Override
        public int pushLimit(int byteLimit) throws IOException {
            if (byteLimit < 0) throw MalformedProtobufException.negativeSize();
            // Compared with what is left, never added to the position first (see ArrayDecoder.pushLimit).
            if (byteLimit > currentLimit - totalBytesRead()) throw MalformedProtobufException.truncated();
            int old = currentLimit;
            currentLimit = totalBytesRead() + byteLimit;
            pushedLimits++;
            return old;
        }

        @Override
        public void popLimit(int oldLimit) {
            currentLimit = oldLimit;
            pushedLimits--;
        }

        @Override
        public int getBytesUntilLimit() {
            if (currentLimit == Integer.MAX_VALUE) return Integer.MAX_VALUE;
            return currentLimit - totalBytesRead();
        }

        @Override
        public byte readRawByte() throws IOException {
            if (totalBytesRead() >= currentLimit) throw MalformedProtobufException.truncated();
            if (bufferPos == bufferSize && !refill()) {
                throw MalformedProtobufException.truncated();
            }
            return buffer[bufferPos++];
        }

        @Override
        public byte[] readRawBytes(int size) throws IOException {
            checkReadable(size);
            if (size == 0) return EMPTY_BYTES;
            if (size > buffer.length) return readLargeRawBytes(size);
            // At most the size of the buffer: allocated at once.
            byte[] out = new byte[size];
            int filled = 0;
            while (filled < size) {
                int available = bufferSize - bufferPos;
                if (available == 0) {
                    if (!refill()) throw MalformedProtobufException.truncated();
                    continue;
                }
                int chunk = Math.min(available, size - filled);
                System.arraycopy(buffer, bufferPos, out, filled, chunk);
                bufferPos += chunk;
                filled += chunk;
            }
            return out;
        }

        /**
         * A value longer than the buffer, within the limits already: what the buffer holds, then chunks read straight
         * from the stream, joined once they are all there. A stream that ends early costs the bytes it sent.
         */
        private byte[] readLargeRawBytes(int size) throws IOException {
            byte[] head = Arrays.copyOfRange(buffer, bufferPos, bufferSize);
            totalBytesRetired += bufferSize;
            bufferPos = 0;
            bufferSize = 0;
            java.util.List<byte[]> chunks = new java.util.ArrayList<>();
            int remaining = size - head.length;
            while (remaining > 0) {
                byte[] chunk = new byte[Math.min(remaining, CHUNK_SIZE)];
                int filled = 0;
                while (filled < chunk.length) {
                    int read = in.read(chunk, filled, chunk.length - filled);
                    if (read <= 0) {
                        eof = true;
                        throw MalformedProtobufException.truncated();
                    }
                    filled += read;
                    totalBytesRetired += read;
                }
                chunks.add(chunk);
                remaining -= chunk.length;
            }
            byte[] out = Arrays.copyOf(head, size);
            int position = head.length;
            for (byte[] chunk : chunks) {
                System.arraycopy(chunk, 0, out, position, chunk.length);
                position += chunk.length;
            }
            return out;
        }

        @Override
        public void skipRawBytes(int size) throws IOException {
            checkReadable(size);
            int remaining = size;
            while (remaining > 0) {
                int available = bufferSize - bufferPos;
                if (available == 0) {
                    if (!refill()) throw MalformedProtobufException.truncated();
                    continue;
                }
                int chunk = Math.min(available, remaining);
                bufferPos += chunk;
                remaining -= chunk;
            }
        }

        @Override
        public int readRawVarint32() throws IOException {
            return (int) readRawVarint64();
        }

        @Override
        public long readRawVarint64() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                byte b = readRawByte();
                result |= ((long) (b & 0x7F)) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw MalformedProtobufException.malformedVarint();
        }

        @Override
        public int readRawLittleEndian32() throws IOException {
            int b1 = readRawByte() & 0xFF;
            int b2 = readRawByte() & 0xFF;
            int b3 = readRawByte() & 0xFF;
            int b4 = readRawByte() & 0xFF;
            return b1 | (b2 << 8) | (b3 << 16) | (b4 << 24);
        }

        @Override
        public long readRawLittleEndian64() throws IOException {
            long b1 = readRawByte() & 0xFFL;
            long b2 = readRawByte() & 0xFFL;
            long b3 = readRawByte() & 0xFFL;
            long b4 = readRawByte() & 0xFFL;
            long b5 = readRawByte() & 0xFFL;
            long b6 = readRawByte() & 0xFFL;
            long b7 = readRawByte() & 0xFFL;
            long b8 = readRawByte() & 0xFFL;
            return b1 | (b2 << 8) | (b3 << 16) | (b4 << 24)
                    | (b5 << 32) | (b6 << 40) | (b7 << 48) | (b8 << 56);
        }
    }

    private static final byte[] EMPTY_BYTES = new byte[0];

    /**
     * SPI optionnelle pour collecter les champs inconnus lors d'un skip
     * (forward-compat Edition 2023). Le runtime fournit un recorder via le
     * binding; the SPI is exposed here to decouple the decoder from the binding.
     */
    public interface UnknownFieldRecorder {
        void recordVarint(int fieldNumber, long value);
        void recordFixed64(int fieldNumber, long value);
        void recordLengthDelimited(int fieldNumber, byte[] value);
        void recordFixed32(int fieldNumber, int value);

        /**
         * Records an unknown group: {@code content} holds the fields between its START_GROUP and END_GROUP tags,
         * those tags excluded. The fields inside a group are never recorded as fields of the message. The default
         * drops the group.
         */
        default void recordGroup(int fieldNumber, byte[] content) {
            // A recorder written before groups were recorded keeps none.
        }
    }
}
