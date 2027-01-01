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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Collects wire fields whose number is ignored by the local schema.
 *
 * <p>Forward compatibility required by Edition 2023 (§Unknown Fields): a message
 * serialized by a newer version of the schema must be able to pass through an
 * older version of the code without loss. Each unknown field is stored
 * with its original number and wire type, and re-emitted as-is when
 * {@code writeTo} is called.</p>
 *
 * <p>Immutable. {@link Builder} for construction; {@link #writeTo(CodedOutputStream)}
 * re-emits fields in insertion order.</p>
 */
public final class UnknownFieldSet {

    public static final UnknownFieldSet EMPTY = new UnknownFieldSet(List.of());

    /**
     * The fields by number, built from {@link #orderedEntries} the first time something asks for them: a message read
     * from the wire keeps its entries only, a small object each, and pays for the view when it is looked at.
     */
    private final AtomicReference<Map<Integer, Field>> fields = new AtomicReference<>();
    /**
     * Flat list of occurrences in the exact order they were read from the wire.
     * Lets {@link #writeTo(CodedOutputStream)} re-emit while preserving
     * per-occurrence order (required by the Google conformance {@code UnknownOrdering}
     * test).
     */
    private final List<RawEntry> orderedEntries;

    private UnknownFieldSet(List<RawEntry> orderedEntries) {
        this.orderedEntries = orderedEntries;
    }

    public boolean isEmpty() {
        return orderedEntries.isEmpty();
    }

    public Map<Integer, Field> asMap() {
        return Collections.unmodifiableMap(fields());
    }

    public Field get(int fieldNumber) {
        return fields().get(fieldNumber);
    }

    /** The fields by number, in the order their first entry was read. */
    private Map<Integer, Field> fields() {
        Map<Integer, Field> view = fields.get();
        if (view == null) {
            Map<Integer, FieldBuilder> builders = new LinkedHashMap<>();
            for (RawEntry e : orderedEntries) e.addTo(builders.computeIfAbsent(e.fieldNumber, _ -> new FieldBuilder()));
            Map<Integer, Field> snapshot = LinkedHashMap.newLinkedHashMap(builders.size());
            for (Map.Entry<Integer, FieldBuilder> e : builders.entrySet()) snapshot.put(e.getKey(), e.getValue().toField());
            view = Collections.unmodifiableMap(snapshot);
            // Two threads may build the same view: the first stored is kept.
            if (!fields.compareAndSet(null, view)) view = fields.get();
        }
        return view;
    }

    /**
     * Re-emits all stored unknown fields. The preserved order is the
     * exact original <b>per-occurrence</b> order on the wire (cf. {@link #orderedEntries}).
     */
    public void writeTo(CodedOutputStream out) throws IOException {
        for (RawEntry e : orderedEntries) {
            e.writeTo(out);
        }
    }

    /** Size in bytes needed to re-emit unknown fields. */
    public int getSerializedSize() {
        int total = 0;
        for (RawEntry e : orderedEntries) {
            total += e.getSerializedSize();
        }
        return total;
    }

    public static Builder newBuilder() {
        return new Builder();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof UnknownFieldSet other && fields().equals(other.fields());
    }

    @Override
    public int hashCode() {
        return fields().hashCode();
    }

    /**
     * Field-number aggregator: all observed wire types for a
     * given number are concatenated into parallel lists (the same number
     * can appear multiple times with different wire types, e.g.
     * transition from packed → expanded between schema versions).
     */
    public static final class Field {
        private final List<Long> varints;
        private final List<Integer> fixed32s;
        private final List<Long> fixed64s;
        private final List<byte[]> lengthDelimited;
        private final List<byte[]> groups;

        private Field(List<Long> varints,
                      List<Integer> fixed32s,
                      List<Long> fixed64s,
                      List<byte[]> lengthDelimited,
                      List<byte[]> groups) {
            this.varints = varints;
            this.fixed32s = fixed32s;
            this.fixed64s = fixed64s;
            this.lengthDelimited = lengthDelimited;
            this.groups = groups;
        }

        public List<Long> varints() { return varints; }
        public List<Integer> fixed32s() { return fixed32s; }
        public List<Long> fixed64s() { return fixed64s; }
        public List<byte[]> lengthDelimited() { return lengthDelimited; }

        /**
         * The groups of this field number, each as the fields between its START_GROUP and END_GROUP tags. The
         * fields inside a group are kept there, never as fields of the message. The arrays are copies: changing one
         * does not change what the set writes back.
         */
        public List<byte[]> groups() {
            return groups.stream().map(byte[]::clone).toList();
        }

        void writeTo(int fieldNumber, CodedOutputStream out) throws IOException {
            for (long v : varints) {
                out.writeTag(fieldNumber, WireFormat.WIRETYPE_VARINT);
                out.writeRawVarint64(v);
            }
            for (int v : fixed32s) {
                out.writeTag(fieldNumber, WireFormat.WIRETYPE_FIXED32);
                out.writeRawLittleEndian32(v);
            }
            for (long v : fixed64s) {
                out.writeTag(fieldNumber, WireFormat.WIRETYPE_FIXED64);
                out.writeRawLittleEndian64(v);
            }
            for (byte[] v : lengthDelimited) {
                out.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                out.writeRawVarint32(v.length);
                out.writeRawBytes(v, 0, v.length);
            }
            for (byte[] v : groups) {
                RawEntry.writeGroup(fieldNumber, v, out);
            }
        }

        int getSerializedSize(int fieldNumber) {
            int total = 0;
            int tagSize = CodedOutputStream.computeRawVarint32Size(WireFormat.makeTag(fieldNumber, 0));
            for (long v : varints) {
                total += tagSize + CodedOutputStream.computeRawVarint64Size(v);
            }
            total += (tagSize + 4) * fixed32s.size();
            total += (tagSize + 8) * fixed64s.size();
            for (byte[] v : lengthDelimited) {
                total += tagSize + CodedOutputStream.computeRawVarint32Size(v.length) + v.length;
            }
            for (byte[] v : groups) {
                total += 2 * tagSize + v.length;
            }
            return total;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Field other)) return false;
            return varints.equals(other.varints)
                    && fixed32s.equals(other.fixed32s)
                    && fixed64s.equals(other.fixed64s)
                    && byteListsEqual(lengthDelimited, other.lengthDelimited)
                    && byteListsEqual(groups, other.groups);
        }

        @Override
        public int hashCode() {
            int h = varints.hashCode();
            h = 31 * h + fixed32s.hashCode();
            h = 31 * h + fixed64s.hashCode();
            for (byte[] b : lengthDelimited) h = 31 * h + java.util.Arrays.hashCode(b);
            for (byte[] b : groups) h = 31 * h + java.util.Arrays.hashCode(b);
            return h;
        }

        private static boolean byteListsEqual(List<byte[]> a, List<byte[]> b) {
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) {
                if (!java.util.Arrays.equals(a.get(i), b.get(i))) return false;
            }
            return true;
        }
    }

    /**
     * Builds an {@link UnknownFieldSet}. Implements the
     * {@link CodedInputStream.UnknownFieldRecorder} interface to plug directly
     * into {@code skipField(tag, recorder)}.
     */
    public static final class Builder implements CodedInputStream.UnknownFieldRecorder {
        private final List<RawEntry> entries = new ArrayList<>();

        @Override
        public void recordVarint(int fieldNumber, long value) {
            entries.add(RawEntry.varint(fieldNumber, value));
        }

        @Override
        public void recordFixed64(int fieldNumber, long value) {
            entries.add(RawEntry.fixed64(fieldNumber, value));
        }

        @Override
        public void recordLengthDelimited(int fieldNumber, byte[] value) {
            entries.add(RawEntry.lengthDelimited(fieldNumber, value));
        }

        @Override
        public void recordFixed32(int fieldNumber, int value) {
            entries.add(RawEntry.fixed32(fieldNumber, value));
        }

        /**
         * Records a group, {@code content} holding the fields between its tags. The content is copied, and must be
         * a sequence of complete fields whose groups are balanced: a stray END_GROUP tag would close the group early
         * when it is written back, and the fields after it would read as fields of the message.
         *
         * @throws IllegalArgumentException if {@code fieldNumber} is no valid field number, or {@code content} is
         *                                  not a sequence of complete, balanced fields
         */
        @Override
        public void recordGroup(int fieldNumber, byte[] content) {
            if (fieldNumber < WireFormat.FIRST_FIELD_NUMBER || fieldNumber > WireFormat.MAX_FIELD_NUMBER) {
                throw new IllegalArgumentException("Invalid field number for a group: " + fieldNumber);
            }
            byte[] copy = content.clone();
            checkComplete(copy);
            recordReadGroup(fieldNumber, copy);
        }

        /** Records a group whose content {@link CodedInputStream} has just read, field by field: no check. */
        void recordReadGroup(int fieldNumber, byte[] content) {
            entries.add(RawEntry.group(fieldNumber, content));
        }

        private static void checkComplete(byte[] content) {
            CodedInputStream in = CodedInputStream.newInstance(content);
            // Groups are skipped without recursion: the nesting of a content is no risk to check.
            in.setRecursionLimit(Integer.MAX_VALUE);
            try {
                for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
                    in.skipField(tag);
                }
            } catch (IOException e) {
                throw new IllegalArgumentException(
                        "The content of a group must be complete fields, its groups balanced: " + e.getMessage(), e);
            }
        }

        public UnknownFieldSet build() {
            if (entries.isEmpty()) return EMPTY;
            return new UnknownFieldSet(List.copyOf(entries));
        }
    }

    /**
     * A single wire occurrence of an unknown field, in arrival order. A plain class, not a
     * record: it is never compared, and a record would compare its bytes by identity.
     */
    private static final class RawEntry {
        private final int fieldNumber;
        private final int wireType;
        private final long varintOrFixed64;
        private final int fixed32;
        /** The payload of a length-delimited field, or the content of a group. */
        private final byte[] bytes;

        private RawEntry(int fieldNumber, int wireType, long varintOrFixed64, int fixed32, byte[] bytes) {
            this.fieldNumber = fieldNumber;
            this.wireType = wireType;
            this.varintOrFixed64 = varintOrFixed64;
            this.fixed32 = fixed32;
            this.bytes = bytes;
        }

        static RawEntry varint(int fn, long v) {
            return new RawEntry(fn, WireFormat.WIRETYPE_VARINT, v, 0, null);
        }

        static RawEntry fixed64(int fn, long v) {
            return new RawEntry(fn, WireFormat.WIRETYPE_FIXED64, v, 0, null);
        }

        static RawEntry fixed32(int fn, int v) {
            return new RawEntry(fn, WireFormat.WIRETYPE_FIXED32, 0L, v, null);
        }

        static RawEntry lengthDelimited(int fn, byte[] v) {
            return new RawEntry(fn, WireFormat.WIRETYPE_LENGTH_DELIMITED, 0L, 0, v);
        }

        /** A group: {@code content} is what lies between its START_GROUP and END_GROUP tags. */
        static RawEntry group(int fn, byte[] content) {
            return new RawEntry(fn, WireFormat.WIRETYPE_START_GROUP, 0L, 0, content);
        }

        static void writeGroup(int fieldNumber, byte[] content, CodedOutputStream out) throws IOException {
            out.writeTag(fieldNumber, WireFormat.WIRETYPE_START_GROUP);
            out.writeRawBytes(content, 0, content.length);
            out.writeTag(fieldNumber, WireFormat.WIRETYPE_END_GROUP);
        }

        /** Adds this occurrence to the lists of its field number. */
        void addTo(FieldBuilder field) {
            switch (wireType) {
                case WireFormat.WIRETYPE_VARINT -> field.varints.add(varintOrFixed64);
                case WireFormat.WIRETYPE_FIXED64 -> field.fixed64s.add(varintOrFixed64);
                case WireFormat.WIRETYPE_FIXED32 -> field.fixed32s.add(fixed32);
                case WireFormat.WIRETYPE_LENGTH_DELIMITED -> field.lengthDelimited.add(bytes);
                default -> field.groups.add(bytes);
            }
        }

        void writeTo(CodedOutputStream out) throws IOException {
            if (wireType == WireFormat.WIRETYPE_START_GROUP) {
                writeGroup(fieldNumber, bytes, out);
                return;
            }
            out.writeTag(fieldNumber, wireType);
            switch (wireType) {
                case WireFormat.WIRETYPE_VARINT -> out.writeRawVarint64(varintOrFixed64);
                case WireFormat.WIRETYPE_FIXED64 -> out.writeRawLittleEndian64(varintOrFixed64);
                case WireFormat.WIRETYPE_FIXED32 -> out.writeRawLittleEndian32(fixed32);
                case WireFormat.WIRETYPE_LENGTH_DELIMITED -> {
                    out.writeRawVarint32(bytes.length);
                    out.writeRawBytes(bytes, 0, bytes.length);
                }
                default -> throw new IOException("Invalid wire type for unknown field: " + wireType);
            }
        }

        int getSerializedSize() {
            int tagSize = CodedOutputStream.computeRawVarint32Size(
                    WireFormat.makeTag(fieldNumber, wireType));
            return switch (wireType) {
                case WireFormat.WIRETYPE_VARINT ->
                        tagSize + CodedOutputStream.computeRawVarint64Size(varintOrFixed64);
                case WireFormat.WIRETYPE_FIXED64 -> tagSize + 8;
                case WireFormat.WIRETYPE_FIXED32 -> tagSize + 4;
                case WireFormat.WIRETYPE_LENGTH_DELIMITED -> tagSize
                        + CodedOutputStream.computeRawVarint32Size(bytes.length)
                        + bytes.length;
                // The END_GROUP tag has the size of the START_GROUP one: same field number, wire type below 8.
                case WireFormat.WIRETYPE_START_GROUP -> 2 * tagSize + bytes.length;
                default -> 0;
            };
        }
    }

    private static final class FieldBuilder {
        final List<Long> varints = new ArrayList<>();
        final List<Integer> fixed32s = new ArrayList<>();
        final List<Long> fixed64s = new ArrayList<>();
        final List<byte[]> lengthDelimited = new ArrayList<>();
        final List<byte[]> groups = new ArrayList<>();

        Field toField() {
            return new Field(
                    List.copyOf(varints),
                    List.copyOf(fixed32s),
                    List.copyOf(fixed64s),
                    List.copyOf(lengthDelimited),
                    List.copyOf(groups));
        }
    }
}
