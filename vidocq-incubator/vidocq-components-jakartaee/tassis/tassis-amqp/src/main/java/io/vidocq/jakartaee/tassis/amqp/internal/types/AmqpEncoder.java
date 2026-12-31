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
package io.vidocq.jakartaee.tassis.amqp.internal.types;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Writes values in the encodings of AMQP 1.0 (part 1, §1.6), always the shortest one the value
 * allows. What it accepts is the Java representation of each AMQP type: see {@link AmqpType}.
 */
public final class AmqpEncoder {

    private final Output out;

    private AmqpEncoder(Output out) {
        this.out = out;
    }

    /** Returns the encoding of {@code value}. */
    public static byte[] encode(Object value) {
        Output out = new Output(64);
        new AmqpEncoder(out).write(value);
        return out.octets();
    }

    /**
     * Returns the encodings of the values, one after the other, written to one array.
     *
     * @param expected about how many octets that will be: an array of that size is not grown
     */
    public static byte[] encodeAll(List<?> values, int expected) {
        Output out = new Output(expected);
        AmqpEncoder encoder = new AmqpEncoder(out);
        for (Object value : values) {
            encoder.write(value);
        }
        return out.octets();
    }

    /** A byte array that grows, written in network byte order. */
    private static final class Output extends ByteArrayOutputStream {

        Output(int expected) {
            super(expected);
        }

        /** What was written: the array itself when it is exactly full, which spares a copy. */
        byte[] octets() {
            return count == buf.length ? buf : toByteArray();
        }

        /** Appends what was written to another output, without an array in between. */
        void appendTo(Output other) {
            other.write(buf, 0, count);
        }

        void u8(int value) {
            super.write(value);
        }

        void u16(int value) {
            super.write(value >>> 8);
            super.write(value);
        }

        void u32(long value) {
            super.write((int) (value >>> 24));
            super.write((int) (value >>> 16));
            super.write((int) (value >>> 8));
            super.write((int) value);
        }

        void u64(long value) {
            u32(value >>> 32);
            u32(value);
        }

        void bytes(byte[] bytes) {
            super.write(bytes, 0, bytes.length);
        }
    }

    private void write(Object value) {
        switch (value) {
            case null -> out.u8(0x40);
            case Boolean b -> out.u8(b.booleanValue() ? 0x41 : 0x42);
            case UByte(byte bits) -> {
                out.u8(0x50);
                out.u8(bits);
            }
            case UShort(short bits) -> {
                out.u8(0x60);
                out.u16(bits);
            }
            case UInt u -> unsignedInt(u.value());
            case ULong(long bits) -> unsignedLong(bits);
            case Byte b -> {
                out.u8(0x51);
                out.u8(b);
            }
            case Short s -> {
                out.u8(0x61);
                out.u16(s);
            }
            case Integer i -> signedInt(i);
            case Long l -> signedLong(l);
            case Float f -> {
                out.u8(0x72);
                out.u32(Float.floatToRawIntBits(f));
            }
            case Double d -> {
                out.u8(0x82);
                out.u64(Double.doubleToRawLongBits(d));
            }
            case Decimal32(int bits) -> {
                out.u8(0x74);
                out.u32(bits);
            }
            case Decimal64(long bits) -> {
                out.u8(0x84);
                out.u64(bits);
            }
            case Decimal128(long most, long least) -> {
                out.u8(0x94);
                out.u64(most);
                out.u64(least);
            }
            case AmqpChar(int codePoint) -> {
                out.u8(0x73);
                out.u32(codePoint);
            }
            case Character c -> {
                out.u8(0x73);
                out.u32(c);
            }
            case Timestamp(long millis) -> {
                out.u8(0x83);
                out.u64(millis);
            }
            case UUID u -> {
                out.u8(0x98);
                out.u64(u.getMostSignificantBits());
                out.u64(u.getLeastSignificantBits());
            }
            case Binary b -> variable(0xA0, b.array());
            case byte[] b -> variable(0xA0, b);
            case String s -> variable(0xA1, s.getBytes(StandardCharsets.UTF_8));
            case Symbol(String name) -> variable(0xA3, name.getBytes(StandardCharsets.US_ASCII));
            case List<?> list -> list(list);
            case Map<?, ?> map -> map(map);
            case AmqpArray array -> array(array);
            case Described(Object descriptor, Object content) -> {
                out.u8(0x00);
                write(descriptor);
                write(content);
            }
            case DescribedType described -> {
                out.u8(0x00);
                write(described.descriptorCode());
                write(described.describedValue());
            }
            default -> throw new IllegalArgumentException(
                    value.getClass().getName() + " has no AMQP encoding");
        }
    }

    /** A uint in its smallest form: the empty one for zero, then one octet, then four (§1.6.3). */
    private void unsignedInt(long v) {
        if (v == 0) {
            out.u8(0x43);
        } else if (v <= 0xFF) {
            out.u8(0x52);
            out.u8((int) v);
        } else {
            out.u8(0x70);
            out.u32(v);
        }
    }

    /** A ulong in its smallest form: the empty one for zero, then one octet, then eight (§1.6.5). */
    private void unsignedLong(long v) {
        if (v == 0) {
            out.u8(0x44);
        } else if (v > 0 && v <= 0xFF) {
            out.u8(0x53);
            out.u8((int) v);
        } else {
            out.u8(0x80);
            out.u64(v);
        }
    }

    /** An int in its smallest form: one octet when it fits, else four (§1.6.7). */
    private void signedInt(int i) {
        if (i >= Byte.MIN_VALUE && i <= Byte.MAX_VALUE) {
            out.u8(0x54);
            out.u8(i);
        } else {
            out.u8(0x71);
            out.u32(i);
        }
    }

    /** A long in its smallest form: one octet when it fits, else eight (§1.6.9). */
    private void signedLong(long l) {
        if (l >= Byte.MIN_VALUE && l <= Byte.MAX_VALUE) {
            out.u8(0x55);
            out.u8((int) l);
        } else {
            out.u8(0x81);
            out.u64(l);
        }
    }

    /** {@code code} is the one-octet-length form; the four-octet form is {@code code + 0x10} (§1.6.19). */
    private void variable(int code, byte[] bytes) {
        if (bytes.length <= 0xFF) {
            out.u8(code);
            out.u8(bytes.length);
        } else {
            out.u8(code + 0x10);
            out.u32(bytes.length);
        }
        out.bytes(bytes);
    }

    private void list(List<?> list) {
        if (list.isEmpty()) {
            out.u8(0x45);
            return;
        }
        Output items = new Output(64);
        AmqpEncoder nested = new AmqpEncoder(items);
        for (Object item : list) {
            nested.write(item);
        }
        compound(0xC0, list.size(), items);
    }

    private void map(Map<?, ?> map) {
        Output items = new Output(64);
        AmqpEncoder nested = new AmqpEncoder(items);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            nested.write(entry.getKey());
            nested.write(entry.getValue());
        }
        compound(0xC1, map.size() * 2, items);
    }

    /**
     * {@code code} is the one-octet form; the four-octet form is {@code code + 0x10}. The size
     * counts the count field and the items (§1.6.22).
     */
    private void compound(int code, int count, Output items) {
        if (items.size() + 1 <= 0xFF && count <= 0xFF) {
            out.u8(code);
            out.u8(items.size() + 1);
            out.u8(count);
        } else {
            out.u8(code + 0x10);
            out.u32(items.size() + 4L);
            out.u32(count);
        }
        items.appendTo(out);
    }

    /** The constructor is written once, then each element without one (§1.6.24). */
    private void array(AmqpArray array) {
        Output body = new Output(64);
        AmqpEncoder nested = new AmqpEncoder(body);
        if (array.descriptor() != null) {
            body.u8(0x00);
            nested.write(array.descriptor());
        }
        nested.elements(array.elementType(), array.elements());
        compound(0xE0, array.elements().size(), body);
    }

    /**
     * Writes the constructor shared by the elements, then the elements. All of them take the
     * same encoding, hence the full-width one for the types that have a shorter form.
     */
    @SuppressWarnings("java:S1612") // method references to the writer are ambiguous between the boxed and primitive overloads
    private void elements(AmqpType type, List<?> elements) {
        switch (type) {
            case NULL -> nulls(type, elements);
            case BOOLEAN -> fixed(0x56, type, Boolean.class, elements, b -> out.u8(b.booleanValue() ? 1 : 0));
            case UBYTE -> fixed(0x50, type, UByte.class, elements, u -> out.u8(u.bits()));
            case USHORT -> fixed(0x60, type, UShort.class, elements, u -> out.u16(u.bits()));
            case UINT -> fixed(0x70, type, UInt.class, elements, u -> out.u32(u.bits()));
            case ULONG -> fixed(0x80, type, ULong.class, elements, u -> out.u64(u.bits()));
            case BYTE -> fixed(0x51, type, Byte.class, elements, b -> out.u8(b));
            case SHORT -> fixed(0x61, type, Short.class, elements, v -> out.u16(v));
            case INT -> fixed(0x71, type, Integer.class, elements, v -> out.u32(v));
            case LONG -> fixed(0x81, type, Long.class, elements, v -> out.u64(v));
            case FLOAT -> fixed(0x72, type, Float.class, elements, f -> out.u32(Float.floatToRawIntBits(f)));
            case DOUBLE -> fixed(0x82, type, Double.class, elements, d -> out.u64(Double.doubleToRawLongBits(d)));
            case DECIMAL32 -> fixed(0x74, type, Decimal32.class, elements, d -> out.u32(d.bits()));
            case DECIMAL64 -> fixed(0x84, type, Decimal64.class, elements, d -> out.u64(d.bits()));
            case DECIMAL128 -> fixed(0x94, type, Decimal128.class, elements, d -> {
                out.u64(d.mostSignificantBits());
                out.u64(d.leastSignificantBits());
            });
            case CHAR -> fixed(0x73, type, AmqpChar.class, elements, c -> out.u32(c.codePoint()));
            case TIMESTAMP -> fixed(0x83, type, Timestamp.class, elements, t -> out.u64(t.millis()));
            case UUID -> fixed(0x98, type, UUID.class, elements, uuid -> {
                out.u64(uuid.getMostSignificantBits());
                out.u64(uuid.getLeastSignificantBits());
            });
            case BINARY -> variableElements(0xA0,
                    elements.stream().map(element -> as(Binary.class, type, element).array()).toList());
            case STRING -> variableElements(0xA1, elements.stream()
                    .map(element -> as(String.class, type, element).getBytes(StandardCharsets.UTF_8)).toList());
            case SYMBOL -> variableElements(0xA3, elements.stream()
                    .map(element -> as(Symbol.class, type, element).value().getBytes(StandardCharsets.US_ASCII))
                    .toList());
            case LIST -> fixed(0xD0, type, List.class, elements, this::wideList);
            case MAP -> fixed(0xD1, type, Map.class, elements, this::wideMap);
            case ARRAY -> fixed(0xF0, type, AmqpArray.class, elements, this::wideArray);
            default -> throw new IllegalArgumentException("no encoding for an array of " + type);
        }
    }

    private void nulls(AmqpType type, List<?> elements) {
        out.u8(0x40);
        for (Object element : elements) {
            if (element != null) {
                throw mismatch(type, element);
            }
        }
    }

    /** The constructor {@code code}, then each element, checked to be a {@code expected}, as {@code each} writes it. */
    private <T> void fixed(int code, AmqpType type, Class<T> expected, List<?> elements, Consumer<T> each) {
        out.u8(code);
        for (Object element : elements) {
            each.accept(as(expected, type, element));
        }
    }

    private void wideList(List<?> list) {
        Output items = new Output(64);
        AmqpEncoder nested = new AmqpEncoder(items);
        for (Object item : list) {
            nested.write(item);
        }
        wide(list.size(), items);
    }

    private void wideMap(Map<?, ?> map) {
        Output items = new Output(64);
        AmqpEncoder nested = new AmqpEncoder(items);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            nested.write(entry.getKey());
            nested.write(entry.getValue());
        }
        wide(map.size() * 2, items);
    }

    private void wideArray(AmqpArray array) {
        Output body = new Output(64);
        AmqpEncoder nested = new AmqpEncoder(body);
        if (array.descriptor() != null) {
            body.u8(0x00);
            nested.write(array.descriptor());
        }
        nested.elements(array.elementType(), array.elements());
        wide(array.elements().size(), body);
    }

    /** The size and count of a compound in their four-octet form, then its content. */
    private void wide(int count, Output content) {
        out.u32(content.size() + 4L);
        out.u32(count);
        out.bytes(content.toByteArray());
    }

    private void variableElements(int code, List<byte[]> values) {
        boolean narrow = values.stream().allMatch(value -> value.length <= 0xFF);
        out.u8(narrow ? code : code + 0x10);
        for (byte[] value : values) {
            if (narrow) {
                out.u8(value.length);
            } else {
                out.u32(value.length);
            }
            out.bytes(value);
        }
    }

    private static <T> T as(Class<T> expected, AmqpType type, Object element) {
        if (!expected.isInstance(element)) {
            throw mismatch(type, element);
        }
        return expected.cast(element);
    }

    private static IllegalArgumentException mismatch(AmqpType type, Object element) {
        return new IllegalArgumentException("an array of " + type + " cannot hold " + element);
    }
}
