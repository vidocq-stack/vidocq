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
package io.vidocq.jakartaee.champollion.protobuf.internal;

import io.vidocq.jakartaee.champollion.protobuf.Descriptors;
import io.vidocq.jakartaee.champollion.protobuf.FieldType;
import io.vidocq.jakartaee.champollion.protobuf.Protobuf;
import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Any;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Duration;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Empty;
import io.vidocq.jakartaee.champollion.protobuf.wkt.FieldMask;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Timestamp;
import io.vidocq.jakartaee.champollion.protobuf.wkt.TypeRegistry;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Wrappers;

import java.time.Instant;
import java.time.format.DateTimeFormatter;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import jakarta.json.JsonWriter;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonParser;

import java.io.IOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Implementation of the Proto3 JSON Canonical Mapping. Wired to Jakarta JSON-P
 * (fourni par {@code champollion-jsonp}) via {@code Json.createGenerator} et
 * {@code Json.createParser}.
 */
public final class ProtobufJsonRuntime {

    // A ClassValue, not a ConcurrentHashMap<Class<?>, ...>: a strong map keeps the classes of every application layer
    // a hot reload discarded (BUG-20261102-02); the entry of a ClassValue lives in the class and dies with it.
    private static final ClassValue<JsonBindingPlan> PLANS = new ClassValue<>() {
        @Override
        protected JsonBindingPlan computeValue(Class<?> type) {
            return buildPlan(type);
        }
    };

    /** JSON strings of the non-finite floating-point values (proto3 JSON §float/double). */
    private static final String NAN = "NaN";
    private static final String INFINITY = "Infinity";
    private static final String NEGATIVE_INFINITY = "-Infinity";
    /** Members of the JSON form of an {@code Any}. */
    private static final String ANY_TYPE = "@type";
    private static final String ANY_VALUE = "value";
    /**
     * Levels of JSON objects and arrays a document may nest, the top one at level 0: the recursion limit of the
     * binary reader. The reader recurses once per level, and the JSON-P parser bounds no depth (BUG-20261204-10).
     */
    private static final int RECURSION_LIMIT = io.vidocq.jakartaee.champollion.protobuf.CodedInputStream.DEFAULT_RECURSION_LIMIT;
    /**
     * Bytes of {@code Any} values the writer may unpack along one path from the top message, as a multiple of the
     * value of the outermost {@code Any} on the path. Each unpacked value copies every level below it, and all of
     * them stay live until the innermost is written (BUG-20261205-89). The reader bounds by the same multiple the
     * bytes it encodes for an {@code Any} and those it holds (BUG-20261210-61).
     */
    private static final long ANY_UNPACK_FACTOR = 16;
    /** The least the bytes unpacked along one path may reach, whatever the size of the outermost value. */
    private static final long ANY_UNPACK_FLOOR = 1L << 20;

    private ProtobufJsonRuntime() {}

    // ============================================================ Write

    public static String toJsonString(Object message) {
        StringWriter sw = new StringWriter();
        try (JsonGenerator gen = Json.createGenerator(sw)) {
            writeMessage(planFor(message.getClass()), message, gen);
        }
        return sw.toString();
    }

    public static void toJson(Object message, Writer writer) {
        try (JsonGenerator gen = Json.createGenerator(writer)) {
            writeMessage(planFor(message.getClass()), message, gen);
        }
    }

    public static void toJson(Object message, OutputStream out) {
        try (JsonGenerator gen = Json.createGenerator(out)) {
            writeMessage(planFor(message.getClass()), message, gen);
        }
    }

    /**
     * Writes the top-level message, at level 0. The writer counts the levels as the reader does: a message held by a
     * field is one level further down, an {@code Any} and the message it holds are one level, and the {@code value}
     * of a well-known type in an {@code Any} is one level further down. An {@code Any} is unpacked on the way, so
     * its levels and its bytes exist in no object of the application: past {@link #RECURSION_LIMIT} levels, or past
     * the bytes {@link WritePath} allows, writing one fails (BUG-20261205-89).
     */
    private static void writeMessage(JsonBindingPlan plan, Object message, JsonGenerator gen) {
        // Well-Known Types: specific canonical encoding (non-JSON object).
        if (writeWktTopLevel(message, gen)) return;
        gen.writeStartObject();
        writeMessageBody(plan, message, gen, WritePath.TOP);
        gen.writeEnd();
    }

    /**
     * Where the writer stands: the level of the message it writes, the bytes of {@code Any} values unpacked on the
     * way down to it, and the most it may unpack, set by the outermost {@code Any} of the path.
     */
    private record WritePath(int depth, long unpacked, long budget) {

        static final WritePath TOP = new WritePath(0, 0, 0);

        /** The path to a message one level further down. */
        WritePath down() {
            return new WritePath(depth + 1, unpacked, budget);
        }

        /** The path below an {@code Any} at this level whose value of {@code length} bytes is unpacked here. */
        WritePath unpacking(int length) {
            long limit = unpacked == 0 ? Math.max(ANY_UNPACK_FLOOR, ANY_UNPACK_FACTOR * length) : budget;
            long total = unpacked + length;
            if (total > limit) {
                throw new java.io.UncheckedIOException(new IOException(
                        "JSON message would unpack more than " + limit + " bytes of nested Any values"));
            }
            return new WritePath(depth, total, limit);
        }
    }

    /**
     * Writes the fields of a message inside an object already open: the top-level message, a nested one, or the
     * fields an {@code Any} flattens next to its {@code @type}; the message is at {@code path}.
     */
    private static void writeMessageBody(JsonBindingPlan plan, Object message, JsonGenerator gen, WritePath path) {
        // M6.9: retrieve the UnknownFieldSet to re-emit unknown enum values
        // (proto3 JSON §enum spec: preservation + re-emission as numeric).
        io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet unknownFields =
                readUnknownFieldSet(plan, message);
        WritePath below = path.down();

        for (FieldBinding fb : plan.fields) {
            Object value;
            try {
                value = fb.getter.invoke(message);
            } catch (Throwable t) {
                throw new IllegalStateException("Failed to read " + plan.recordType.getSimpleName()
                        + "#" + fb.number, t);
            }

            // M6.9: collect unknown enum values for this field number.
            java.util.List<Long> unknownEnumVarints =
                    fb.type == FieldType.ENUM ? unknownVarintsFor(unknownFields, fb.number) : List.of();

            writeField(fb, value, unknownEnumVarints, gen, below);
        }
    }

    /**
     * Writes one field, or nothing when it holds neither a known value nor an unknown enum value
     * to re-emit ({@code unknownEnumVarints} is only ever non-empty for an enum field). A message it holds is at
     * {@code path}.
     */
    private static void writeField(FieldBinding fb, Object value, List<Long> unknownEnumVarints,
                                   JsonGenerator gen, WritePath path) {
        if (fb.type == FieldType.MAP) {
            // proto3 implicit presence
            if (value instanceof Map<?, ?> map && !map.isEmpty()) writeMapField(fb, map, gen, path);
        } else if (fb.repeated) {
            writeRepeatedField(fb, (List<?>) value, unknownEnumVarints, gen, path);
        } else if (!unknownEnumVarints.isEmpty()) {
            // M6.9: unknown enum value — the value was indeed set on the wire/JSON side,
            // just not mappable to a Java constant of the local enum. It takes precedence
            // over the proto3 default and must be re-emitted numerically (last-wins if
            // several wire occurrences).
            gen.write(fb.jsonName,
                    unknownEnumVarints.get(unknownEnumVarints.size() - 1).intValue());
        } else if (value != null && (fb.explicitPresence || !isDefault(fb, value))) {
            writeScalar(fb, value, gen, fb.jsonName, path); // else proto3 implicit presence
        }
    }

    private static void writeMapField(FieldBinding fb, Map<?, ?> map, JsonGenerator gen, WritePath path) {
        gen.writeStartObject(fb.jsonName);
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String k = mapKeyAsString(fb.mapKeyType, e.getKey());
            writeMapValue(fb.mapValueType, e.getValue(), gen, k, path);
        }
        gen.writeEnd();
    }

    private static void writeRepeatedField(FieldBinding fb, List<?> list, List<Long> unknownEnumVarints,
                                           JsonGenerator gen, WritePath path) {
        boolean emptyKnown = list == null || list.isEmpty();
        if (emptyKnown && unknownEnumVarints.isEmpty()) return; // proto3 canonical : omet [] vide
        gen.writeStartArray(fb.jsonName);
        if (list != null) {
            for (Object item : list) {
                if (item != null) writeScalar(fb, item, gen, null, path); // null: unknown enum forward-compat
            }
        }
        // M6.9: append the numeric unknown enum values to the array.
        for (Long v : unknownEnumVarints) gen.write(v.intValue());
        gen.writeEnd();
    }

    /** M6.9: gets the record {@code UnknownFieldSet} if the component exists. */
    private static io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet readUnknownFieldSet(
            JsonBindingPlan plan, Object message) {
        if (plan.unknownFieldsIndex < 0 || plan.unknownFieldsGetter == null) return null;
        try {
            return (io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet)
                    plan.unknownFieldsGetter.invoke(message);
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to read unknownFields", t);
        }
    }

    /** M6.9: varints (unknown enum values) for a given field number, empty when there is none. */
    private static java.util.List<Long> unknownVarintsFor(
            io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet ufs, int fieldNumber) {
        if (ufs == null || ufs.isEmpty()) return List.of();
        io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.Field f = ufs.get(fieldNumber);
        return f == null ? List.of() : f.varints();
    }

    /** Convertit une key de map en string JSON (spec proto3 JSON §maps). */
    private static String mapKeyAsString(FieldType type, Object key) {
        if (key == null) {
            return switch (type) {
                case BOOL -> "false";
                case STRING -> "";
                default -> "0";
            };
        }
        return switch (type) {
            case BOOL -> Boolean.toString((boolean) key);
            case STRING -> (String) key;
            case INT32, SINT32, SFIXED32 -> Integer.toString((int) key);
            case UINT32, FIXED32 -> Long.toString(Integer.toUnsignedLong((int) key));
            case INT64, SINT64, SFIXED64 -> Long.toString((long) key);
            case UINT64, FIXED64 -> Long.toUnsignedString((long) key);
            default -> String.valueOf(key);
        };
    }

    /** Writes a map value according to its FieldType. Reuses the runtime writeScalar. */
    private static void writeMapValue(FieldType type, Object value, JsonGenerator gen, String key, WritePath path) {
        if (value == null) {
            gen.writeNull(key);
            return;
        }
        switch (type) {
            case BOOL -> gen.write(key, (boolean) value);
            case INT32, SINT32, SFIXED32 -> gen.write(key, (int) value);
            case UINT32, FIXED32 -> gen.write(key, Integer.toUnsignedLong((int) value));
            case INT64, SINT64, SFIXED64 -> gen.write(key, Long.toString((long) value));
            case UINT64, FIXED64 -> gen.write(key, Long.toUnsignedString((long) value));
            case FLOAT -> gen.write(key, (float) value);
            case DOUBLE -> gen.write(key, (double) value);
            case STRING -> gen.write(key, (String) value);
            case BYTES -> gen.write(key, java.util.Base64.getEncoder().encodeToString((byte[]) value));
            case ENUM -> gen.write(key, ((Enum<?>) value).name());
            case MESSAGE -> writeMessageValue(value, gen, key, path);
            case MAP -> throw new IllegalStateException("Nested MAP is forbidden");
        }
    }

    private static void writeScalar(FieldBinding fb, Object value, JsonGenerator gen, String key, WritePath path) {
        switch (fb.type) {
            case INT32, SINT32, SFIXED32 -> writeJsonNumber(gen, key, (int) value);
            // Proto3 JSON canonical: uint32 must always appear as
            // a non-negative integer — a "negative" Java int (= value > 2^31)
            // must be promoted to an unsigned long.
            case UINT32, FIXED32 -> writeJsonNumber(gen, key, Integer.toUnsignedLong((int) value));
            // Proto3 canonical: signed int64 always as a string.
            case INT64, SINT64, SFIXED64 -> writeJsonString(gen, key, Long.toString((long) value));
            // Proto3 canonical: unsigned uint64 always as a string, in unsigned representation.
            case UINT64, FIXED64 -> writeJsonString(gen, key, Long.toUnsignedString((long) value));
            case BOOL -> writeJsonBoolean(gen, key, (boolean) value);
            case FLOAT -> writeJsonFloating((float) value, gen, key);
            case DOUBLE -> writeJsonFloating((double) value, gen, key);
            case STRING -> writeJsonString(gen, key, (String) value);
            case BYTES -> writeJsonString(gen, key, Base64.getEncoder().encodeToString((byte[]) value));
            case ENUM -> writeJsonString(gen, key, ((Enum<?>) value).name());
            case MESSAGE -> writeMessageValue(value, gen, key, path);
            case MAP -> throw new IllegalStateException("MAP type should be handled via writeMapField, not writeScalar");
        }
    }

    /**
     * A nested message, at {@code path}: a WKT as its canonical flat value (string/number), any other one as an
     * object.
     */
    private static void writeMessageValue(Object value, JsonGenerator gen, String key, WritePath path) {
        if (writeWktAsValue(value, gen, key, path)) return;
        if (key != null) gen.writeStartObject(key); else gen.writeStartObject();
        writeMessageBody(planFor(value.getClass()), value, gen, path);
        gen.writeEnd();
    }

    // ============================================================ Well-Known Types

    /**
     * Emits the {@code message} as the top level of a JSON document if it
     * is a WKT. Returns {@code true} if handled.
     */
    private static boolean writeWktTopLevel(Object message, JsonGenerator gen) {
        if (message instanceof Empty) {
            gen.writeStartObject().writeEnd();
            return true;
        }
        if (message instanceof Timestamp t) {
            gen.write(formatTimestamp(t));
            return true;
        }
        if (message instanceof Duration d) {
            gen.write(formatDuration(d));
            return true;
        }
        if (message instanceof FieldMask m) {
            gen.write(formatFieldMask(m));
            return true;
        }
        if (message instanceof Any a) {
            writeAny(a, gen, null, WritePath.TOP);
            return true;
        }
        if (message instanceof io.vidocq.jakartaee.champollion.protobuf.wkt.Struct s) {
            writeStructAsObject(s, gen, null);
            return true;
        }
        if (message instanceof io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue lv) {
            writeListValueAsArray(lv, gen, null);
            return true;
        }
        if (message instanceof io.vidocq.jakartaee.champollion.protobuf.wkt.Value v) {
            writeValueDynamic(v, gen, null);
            return true;
        }
        if (message instanceof io.vidocq.jakartaee.champollion.protobuf.wkt.NullValue) {
            gen.writeNull();
            return true;
        }
        return writeWrapperTopLevel(message, gen);
    }

    private static void writeStructAsObject(io.vidocq.jakartaee.champollion.protobuf.wkt.Struct s,
                                            JsonGenerator gen, String key) {
        if (key != null) gen.writeStartObject(key); else gen.writeStartObject();
        if (s.fields() != null) {
            for (var entry : s.fields().entrySet()) {
                writeValueDynamic(entry.getValue(), gen, entry.getKey());
            }
        }
        gen.writeEnd();
    }

    private static void writeListValueAsArray(io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue lv,
                                              JsonGenerator gen, String key) {
        if (key != null) gen.writeStartArray(key); else gen.writeStartArray();
        if (lv.values() != null) {
            for (var v : lv.values()) writeValueDynamic(v, gen, null);
        }
        gen.writeEnd();
    }

    /** Emits a Value while respecting its oneof — null if all sub-fields are null. */
    private static void writeValueDynamic(io.vidocq.jakartaee.champollion.protobuf.wkt.Value v,
                                          JsonGenerator gen, String key) {
        if (v == null || v.nullValue() != null) {
            writeJsonNull(gen, key);
        } else if (v.numberValue() != null) {
            writeJsonDouble(gen, key, v.numberValue());
        } else if (v.stringValue() != null) {
            writeJsonString(gen, key, v.stringValue());
        } else if (v.boolValue() != null) {
            writeJsonBoolean(gen, key, v.boolValue());
        } else if (v.structValue() != null) {
            writeStructAsObject(v.structValue(), gen, key);
        } else if (v.listValue() != null) {
            writeListValueAsArray(v.listValue(), gen, key);
        } else {
            // Absent de tous les sub-fields → null JSON (sentinelle).
            writeJsonNull(gen, key);
        }
    }

    /** Writes {@code v} if it is a well-known type, at {@code path}; returns {@code false} if it is none. */
    private static boolean writeWktAsValue(Object v, JsonGenerator gen, String key, WritePath path) {
        switch (v) {
            case Empty _ -> writeEmptyObject(gen, key);
            case Timestamp t -> writeJsonString(gen, key, formatTimestamp(t));
            case Duration d -> writeJsonString(gen, key, formatDuration(d));
            case FieldMask m -> writeJsonString(gen, key, formatFieldMask(m));
            case Any a -> writeAny(a, gen, key, path);
            case io.vidocq.jakartaee.champollion.protobuf.wkt.Struct s -> writeStructAsObject(s, gen, key);
            case io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue lv -> writeListValueAsArray(lv, gen, key);
            case io.vidocq.jakartaee.champollion.protobuf.wkt.Value vv -> writeValueDynamic(vv, gen, key);
            default -> {
                return writeWrapperAsValue(v, gen, key);
            }
        }
        return true;
    }

    private static void writeEmptyObject(JsonGenerator gen, String key) {
        if (key != null) gen.writeStartObject(key).writeEnd();
        else gen.writeStartObject().writeEnd();
    }

    private static void writeJsonNull(JsonGenerator gen, String key) {
        if (key != null) gen.writeNull(key); else gen.writeNull();
    }

    // ============================================================ Any JSON canonical

    /**
     * Serializes an {@link Any} according to the canonical mapping:
     * <ul>
     *   <li>If the wrapped type is a WKT (Timestamp, Duration, etc.) →
     *       {@code {"@type":"...", "value":<wkt-form>}}</li>
     *   <li>Sinon → {@code {"@type":"...", ...champs aplatis}}</li>
     *   <li>Unknown type → degraded fallback
     *       {@code {"@type":"...", "value":"<base64>"}} (non strictement
     *       canonical but useful for opaque traversal)</li>
     * </ul>
     */
    private static void writeAny(Any any, JsonGenerator gen, String key, WritePath path) {
        // The reader refuses an Any past the limit; here, each level unpacks a value whose own Any is still bytes,
        // so a chain of them costs little to parse, but one stack frame per level to write and a copy of every
        // level below it (BUG-20261205-89).
        if (path.depth() > RECURSION_LIMIT) {
            throw new java.io.UncheckedIOException(tooDeeplyNested(RECURSION_LIMIT));
        }
        String typeUrl = any.type_url();
        // Spec proto3 §any : Any default (typeUrl="" et value vide) → JSON object vide.
        if (typeUrl.isEmpty() && (any.value() == null || any.value().length == 0)) {
            writeEmptyObject(gen, key);
            return;
        }
        String fullName = TypeRegistry.fullNameFromTypeUrl(typeUrl);
        Class<?> type = TypeRegistry.lookup(fullName);

        if (key != null) gen.writeStartObject(key);
        else gen.writeStartObject();
        gen.write(ANY_TYPE, typeUrl);

        if (type == null) {
            // Fallback: unknown type — emits the base64 value.
            gen.write(ANY_VALUE, java.util.Base64.getEncoder().encodeToString(any.value()));
            gen.writeEnd();
            return;
        }

        // Decode the value into the concrete type, within the bytes this path may still unpack.
        WritePath inside = path.unpacking(any.value().length);
        Object wrapped;
        try {
            wrapped = Protobuf.parser(type).parseFrom(any.value());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("Cannot decode Any.value as " + type, e);
        }

        if (isWktClass(type) && type != Empty.class) {
            // WKT: a single "value" field with the WKT canonical format, one level down.
            writeWktAsValue(wrapped, gen, ANY_VALUE, inside.down());
        } else if (type == Empty.class) {
            // Proto3 §any spec: Any wrapping Empty does NOT emit a "value" — only @type.
        } else {
            // Ordinary message: flatten fields at the same level as @type.
            JsonBindingPlan plan = planFor(type);
            writeMessageBody(plan, wrapped, gen, inside);
        }
        gen.writeEnd();
    }

    /**
     * Lit un {@link Any} depuis un {@link JsonParser}. L'event {@code v}
     * passed as a parameter is the {@code START_OBJECT} that begins the Any object.
     * We buffer the whole object in a {@link JsonObject} DOM so we can read
     * {@code @type} before the rest — JSON is unordered.
     *
     * <p>From the document, the object is built here, nesting bounded: {@code getObject()} of the JSON-P parser
     * recurses once per level without a bound. A parser over an object built so returns its part of it.</p>
     */
    private static Any readAny(JsonParser parser, int depth) throws java.io.IOException {
        JsonObject obj = parser instanceof DomJsonParser ? parser.getObject() : readObjectBounded(parser, depth);
        return readAnyFromObject(obj, depth);
    }

    /**
     * JSON objects and arrays an {@code Any} may nest, counted as JSON, the {@code Any} object at {@code depth}:
     * its message is checked again level by level as it is read, but a repeated field or a map adds a JSON level
     * that is no message level, so the bound on the JSON is twice the one on the messages.
     */
    private static final int ANY_JSON_NESTING_LIMIT = 2 * RECURSION_LIMIT;

    /** The members of the object {@code parser} just entered, refusing a container nested past the bound. */
    private static JsonObject readObjectBounded(JsonParser parser, int depth) throws IOException {
        checkJsonNesting(depth);
        jakarta.json.JsonObjectBuilder builder = Json.createObjectBuilder();
        while (nextKey(parser, "key")) {
            String key = parser.getString();
            builder.add(key, readValueBounded(parser, parser.next(), depth + 1));
        }
        return builder.build();
    }

    private static jakarta.json.JsonArray readArrayBounded(JsonParser parser, int depth) throws IOException {
        checkJsonNesting(depth);
        jakarta.json.JsonArrayBuilder builder = Json.createArrayBuilder();
        for (JsonParser.Event e = parser.next(); e != JsonParser.Event.END_ARRAY; e = parser.next()) {
            builder.add(readValueBounded(parser, e, depth + 1));
        }
        return builder.build();
    }

    private static JsonValue readValueBounded(JsonParser parser, JsonParser.Event e, int depth) throws IOException {
        return switch (e) {
            case START_OBJECT -> readObjectBounded(parser, depth);
            case START_ARRAY -> readArrayBounded(parser, depth);
            default -> parser.getValue();
        };
    }

    private static void checkJsonNesting(int depth) throws IOException {
        if (depth > ANY_JSON_NESTING_LIMIT) {
            throw tooDeeplyNested(ANY_JSON_NESTING_LIMIT);
        }
    }

    private static IOException tooDeeplyNested(int limit) {
        return new IOException("JSON message had too many levels of nesting (limit " + limit + ")");
    }

    /**
     * Reads an {@code Any} and checks what encoding it cost. Its value is encoded from what the object holds, and a
     * message in it holding an {@code Any} again had that one encoded first, so that each level copies every level
     * below it: an {@code Any} may encode, its own value and those of the {@code Any} it holds summed, at most
     * {@link #ANY_UNPACK_FACTOR} times its value, once the document has encoded {@link #ANY_UNPACK_FLOOR} bytes in
     * all (BUG-20261210-61). The writer bounds the same chain as it unpacks it (BUG-20261205-89).
     */
    private static Any readAnyFromObject(JsonObject obj, int depth) throws java.io.IOException {
        AnyEncoding encoding = ANY_ENCODING.get();
        long before = encoding.total;
        Any any = readAnyParts(obj, depth).toAny();
        long cost = encoding.total - before;
        if (encoding.total > ANY_UNPACK_FLOOR && cost > ANY_UNPACK_FACTOR * any.value().length) {
            throw new IOException("JSON message would encode " + cost + " bytes of nested Any values for an Any of "
                    + any.value().length + " bytes, more than " + ANY_UNPACK_FACTOR + " times it");
        }
        return any;
    }

    /** The bytes the reader encoded for the values of {@code Any}, in the document being read. */
    private static final class AnyEncoding {
        private long total;
    }

    /** The encoding of the document being read, bound by {@link #fromJsonString}. */
    private static final ScopedValue<AnyEncoding> ANY_ENCODING = ScopedValue.newInstance();

    /** {@code bytes}, the value of an {@code Any} just encoded, counted in the encoding of the document. */
    private static byte[] encodedForAny(byte[] bytes) {
        ANY_ENCODING.get().total += bytes.length;
        return bytes;
    }

    /**
     * An {@code Any} read from JSON, not encoded yet: its type URL, and its value as {@code payload} wrapped in one
     * {@code Any} per type URL of {@code wrappers}, the innermost first. An {@code Any} holding an {@code Any} adds
     * the inner type URL to the wrappers of the inner one, and the chain is encoded once, at the top: encoding each
     * level as it was read copied every level below it (BUG-20261209-124).
     */
    // The payload array is compared, hashed and printed by its content below, as the check asks.
    @SuppressWarnings("ArrayRecordComponent")
    record AnyParts(String typeUrl, byte[] payload, List<String> wrappers) {

        static AnyParts of(String typeUrl, byte[] value) {
            return new AnyParts(typeUrl, value, new ArrayList<>());
        }

        /** By the content of the payload, not by the identity of its array. */
        @Override
        public boolean equals(Object o) {
            return o instanceof AnyParts(String url, byte[] bytes, List<String> around)
                    && typeUrl.equals(url) && java.util.Arrays.equals(payload, bytes) && wrappers.equals(around);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * typeUrl.hashCode() + java.util.Arrays.hashCode(payload)) + wrappers.hashCode();
        }

        @Override
        public String toString() {
            return "AnyParts[typeUrl=" + typeUrl + ", payload=" + java.util.Arrays.toString(payload)
                    + ", wrappers=" + wrappers + "]";
        }

        /** This {@code Any} as the value of an {@code Any} of {@code outerTypeUrl}. */
        AnyParts wrappedIn(String outerTypeUrl) {
            wrappers.add(typeUrl);
            return new AnyParts(outerTypeUrl, payload, wrappers);
        }

        Any toAny() throws IOException {
            return new Any(typeUrl, wrappers.isEmpty() ? payload : encodedForAny(encodeWrapped(payload, wrappers)));
        }
    }

    /** {@code payload} wrapped in one {@code Any} per type URL of {@code wrappers}, innermost first, in one array. */
    private static byte[] encodeWrapped(byte[] payload, List<String> wrappers) throws IOException {
        int n = wrappers.size();
        byte[][] urls = new byte[n][];
        // sizes[i]: the size of the value the i-th wrapper holds; sizes[n]: the whole.
        int[] sizes = new int[n + 1];
        sizes[0] = payload.length;
        for (int i = 0; i < n; i++) {
            urls[i] = wrappers.get(i).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            sizes[i + 1] = Math.addExact(lengthDelimitedSize(urls[i].length), lengthDelimitedSize(sizes[i]));
        }
        byte[] out = new byte[sizes[n]];
        io.vidocq.jakartaee.champollion.protobuf.CodedOutputStream cos = io.vidocq.jakartaee.champollion.protobuf.CodedOutputStream
                .newInstance(out);
        for (int i = n - 1; i >= 0; i--) {
            // Proto3, as the binary encoder writes an Any: an empty type_url or value is left out.
            if (urls[i].length > 0) {
                cos.writeTag(1, io.vidocq.jakartaee.champollion.protobuf.WireFormat.WIRETYPE_LENGTH_DELIMITED);
                cos.writeRawVarint32(urls[i].length);
                cos.writeRawBytes(urls[i], 0, urls[i].length);
            }
            if (sizes[i] > 0) {
                cos.writeTag(2, io.vidocq.jakartaee.champollion.protobuf.WireFormat.WIRETYPE_LENGTH_DELIMITED);
                cos.writeRawVarint32(sizes[i]);
            }
        }
        cos.writeRawBytes(payload, 0, payload.length);
        cos.flush();
        return out;
    }

    /** The size of a length-delimited field of one-byte tag holding {@code length} bytes; 0 when it is empty. */
    private static int lengthDelimitedSize(int length) {
        return length == 0 ? 0
                : Math.addExact(1 + io.vidocq.jakartaee.champollion.protobuf.CodedOutputStream.computeRawVarint32Size(length),
                        length);
    }

    /** The {@code @type} of a non-empty {@code Any} object, checked; {@code null} for {@code {"@type": ""}} alone. */
    private static String anyTypeUrl(JsonObject obj) throws IOException {
        if (!obj.containsKey(ANY_TYPE)) {
            throw new java.io.IOException("Any object must contain @type");
        }
        if (!(obj.get(ANY_TYPE) instanceof JsonString typeString)) {
            // getString threw a ClassCastException on any other value (BUG-20261209-126).
            throw new java.io.IOException("Any.@type must be a JSON string, got " + obj.get(ANY_TYPE).getValueType());
        }
        String typeUrl = typeString.getString();
        // Proto3 §any spec: @type must be of the form '<base>/<full.name>'
        // (typically type.googleapis.com/<full.name>). No slash = invalid.
        // Also: empty @type with other fields present = invalid (a partial Any
        // is ambiguous).
        if (typeUrl.indexOf('/') < 0) {
            if (typeUrl.isEmpty() && obj.size() == 1) return null;
            throw new java.io.IOException("Any.@type invalid: '" + typeUrl + "' (expected base/full.name)");
        }
        return typeUrl;
    }

    private static AnyParts readAnyParts(JsonObject obj, int depth) throws java.io.IOException {
        checkDepth(depth);
        // Spec: empty Any {} = default Any (type_url="", value=byte[0]).
        if (obj.isEmpty()) return AnyParts.of("", new byte[0]);
        String typeUrl = anyTypeUrl(obj);
        // {"@type": ""} seul = Any default.
        if (typeUrl == null) return AnyParts.of("", new byte[0]);
        String fullName = TypeRegistry.fullNameFromTypeUrl(typeUrl);
        Class<?> type = TypeRegistry.lookup(fullName);

        if (type == null) {
            // Fallback : value comme base64
            byte[] valueBytes = obj.get(ANY_VALUE) instanceof JsonString js
                    ? java.util.Base64.getDecoder().decode(js.getString())
                    : new byte[0];
            return AnyParts.of(typeUrl, valueBytes);
        }
        if (type == Any.class && obj.get(ANY_VALUE) instanceof JsonObject inner) {
            // An Any holding an Any, one level down: encoded with the chain it belongs to, not on its own.
            return readAnyParts(inner, depth + 1).wrappedIn(typeUrl);
        }
        if (isWktClass(type)) {
            return AnyParts.of(typeUrl, wktAnyValue(type, fullName, obj.get(ANY_VALUE), depth + 1));
        }

        // Ordinary message: its members are those of the object but @type, at the level of the object. They are
        // read from the object itself: writing them back to a string to parse it again copied the rest of the
        // document at each level. A well-known type above reads its "value" one level down: a JSON level of its own.
        var builder = Json.createObjectBuilder();
        for (var entry : obj.entrySet()) {
            if (!entry.getKey().equals(ANY_TYPE)) builder.add(entry.getKey(), entry.getValue());
        }
        Object wrapped = readFromValue(type, builder.build(), depth);
        return AnyParts.of(typeUrl, encodedForAny(Protobuf.toByteArray(wrapped)));
    }

    /** The bytes of a WKT wrapped in an {@code Any}: its single "value" member, parsed through the WKT machinery. */
    private static byte[] wktAnyValue(Class<?> type, String fullName, JsonValue v, int depth)
            throws java.io.IOException {
        if (v == null) {
            if (type == Empty.class) return new byte[0];
            throw new java.io.IOException("Any/" + fullName + " missing required 'value'");
        }
        // An Any holding an Any as an object never comes here: readAnyParts encodes it with its chain.
        return encodedForAny(Protobuf.toByteArray(readFromValue(type, v, depth)));
    }

    /** Reads a message from a parsed JSON value: an object or an array in place, a scalar from its text. */
    private static Object readFromValue(Class<?> type, JsonValue v, int depth) throws IOException {
        jakarta.json.stream.JsonParserFactory factory = Json.createParserFactory(null);
        try (JsonParser parser = switch (v) {
            case JsonObject o -> new DomJsonParser(factory.createParser(o));
            case jakarta.json.JsonArray a -> new DomJsonParser(factory.createParser(a));
            default -> Json.createParser(new StringReader(jsonValueToString(v)));
        }) {
            return readFrom(type, parser, depth);
        }
    }

    /**
     * A parser over a JSON value {@link #readObjectBounded} built: its nesting is bounded already, and
     * {@code getObject()} returns the object it holds instead of building one again.
     */
    private static final class DomJsonParser implements JsonParser {
        private final JsonParser delegate;

        DomJsonParser(JsonParser delegate) {
            this.delegate = delegate;
        }

        @Override public boolean hasNext() { return delegate.hasNext(); }
        @Override public Event next() { return delegate.next(); }
        @Override public Event currentEvent() { return delegate.currentEvent(); }
        @Override public String getString() { return delegate.getString(); }
        @Override public boolean isIntegralNumber() { return delegate.isIntegralNumber(); }
        @Override public int getInt() { return delegate.getInt(); }
        @Override public long getLong() { return delegate.getLong(); }
        @Override public java.math.BigDecimal getBigDecimal() { return delegate.getBigDecimal(); }
        @Override public jakarta.json.stream.JsonLocation getLocation() { return delegate.getLocation(); }
        @Override public JsonObject getObject() { return delegate.getObject(); }
        @Override public JsonValue getValue() { return delegate.getValue(); }
        @Override public jakarta.json.JsonArray getArray() { return delegate.getArray(); }
        @Override public void skipArray() { delegate.skipArray(); }
        @Override public void skipObject() { delegate.skipObject(); }
        @Override public void close() { delegate.close(); }
    }

    /** Rejects a JSON object or array nested deeper than {@link #RECURSION_LIMIT}. */
    private static void checkDepth(int depth) throws IOException {
        if (depth > RECURSION_LIMIT) {
            throw tooDeeplyNested(RECURSION_LIMIT);
        }
    }

    private static String jsonValueToString(JsonValue v) {
        java.io.StringWriter sw = new java.io.StringWriter();
        try (JsonWriter w = Json.createWriter(sw)) {
            w.write(v);
        }
        return sw.toString();
    }

    private static boolean writeWrapperTopLevel(Object v, JsonGenerator gen) {
        return writeWrapperAsValue(v, gen, null);
    }

    /**
     * Writes a wrapper well-known type as the bare JSON form of its value, under {@code key} or, when it is
     * {@code null}, as an array element or the whole document. The unsigned wrappers are written unsigned.
     */
    private static boolean writeWrapperAsValue(Object v, JsonGenerator gen, String key) {
        switch (v) {
            case Wrappers.DoubleValue(var value) -> writeJsonFloating(value, gen, key);
            case Wrappers.FloatValue(var value) -> writeJsonFloating(value, gen, key);
            case Wrappers.Int64Value(var value) -> writeJsonString(gen, key, Long.toString(value));
            case Wrappers.UInt64Value(var value) -> writeJsonString(gen, key, Long.toUnsignedString(value));
            case Wrappers.Int32Value(var value) -> writeJsonNumber(gen, key, value);
            case Wrappers.UInt32Value(var value) -> writeJsonNumber(gen, key, Integer.toUnsignedLong(value));
            case Wrappers.BoolValue(var value) -> writeJsonBoolean(gen, key, value);
            case Wrappers.StringValue(var value) -> writeJsonString(gen, key, value);
            case Wrappers.BytesValue(var value) ->
                    writeJsonString(gen, key, java.util.Base64.getEncoder().encodeToString(value));
            default -> {
                return false;
            }
        }
        return true;
    }

    private static void writeJsonString(JsonGenerator gen, String key, String value) {
        if (key != null) gen.write(key, value); else gen.write(value);
    }

    private static void writeJsonNumber(JsonGenerator gen, String key, long value) {
        if (key != null) gen.write(key, value); else gen.write(value);
    }

    private static void writeJsonBoolean(JsonGenerator gen, String key, boolean value) {
        if (key != null) gen.write(key, value); else gen.write(value);
    }

    private static void writeJsonDouble(JsonGenerator gen, String key, double value) {
        if (key != null) gen.write(key, value); else gen.write(value);
    }

    /**
     * A float or double (a float is widened, as {@link JsonGenerator} has no float overload): the
     * non-finite values as their proto3 JSON strings, the others as numbers.
     */
    private static void writeJsonFloating(double v, JsonGenerator gen, String key) {
        if (Double.isNaN(v)) writeJsonString(gen, key, NAN);
        else if (Double.isInfinite(v)) writeJsonString(gen, key, v > 0 ? INFINITY : NEGATIVE_INFINITY);
        else writeJsonDouble(gen, key, v);
    }

    /**
     * Spec : {@code google.protobuf.Timestamp.proto} — Restricted to dates
     * between 0001-01-01T00:00:00Z and 9999-12-31T23:59:59.999999999Z.
     */
    private static final long TIMESTAMP_SECONDS_MIN = -62135596800L;
    private static final long TIMESTAMP_SECONDS_MAX = 253402300799L;
    /**
     * Spec : {@code google.protobuf.Duration.proto} — Range approximately
     * ±10,000 years.
     */
    private static final long DURATION_SECONDS_MIN = -315_576_000_000L;
    private static final long DURATION_SECONDS_MAX = 315_576_000_000L;
    private static final int NANOS_MAX = 999_999_999;

    private static String formatTimestamp(Timestamp t) {
        long sec = t.seconds();
        int nanos = t.nanos();
        if (sec < TIMESTAMP_SECONDS_MIN || sec > TIMESTAMP_SECONDS_MAX) {
            throw new IllegalArgumentException(
                    "Timestamp seconds out of range [" + TIMESTAMP_SECONDS_MIN
                            + ", " + TIMESTAMP_SECONDS_MAX + "]: " + sec);
        }
        if (nanos < 0 || nanos > NANOS_MAX) {
            throw new IllegalArgumentException(
                    "Timestamp nanos out of range [0, " + NANOS_MAX + "]: " + nanos);
        }
        Instant instant = t.toInstant();
        // RFC 3339 / ISO-8601 — fraction nanoseconde optionnelle, toujours suffixe Z.
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    private static String formatDuration(Duration d) {
        long sec = d.seconds();
        int nanos = d.nanos();
        checkDurationRange(sec, nanos);
        StringBuilder sb = new StringBuilder();
        // Negative representation: sign on seconds OR nanos (proto guarantees the same sign).
        boolean negative = sec < 0 || nanos < 0;
        if (negative) {
            sb.append('-');
            sec = -sec;
            nanos = -nanos;
        }
        sb.append(sec);
        if (nanos > 0) {
            sb.append('.');
            // Adaptive precision: 3, 6 or 9 digits depending on what is needed.
            String s = String.format("%09d", nanos);
            int trim = s.length();
            while (trim > 3 && s.charAt(trim - 1) == '0') trim--;
            // Rounded up to a multiple of 3 (3, 6, or 9 canonical digits).
            int width = (trim + 2) / 3 * 3;
            sb.append(s, 0, width);
        }
        sb.append('s');
        return sb.toString();
    }

    private static void checkDurationRange(long sec, int nanos) {
        if (sec < DURATION_SECONDS_MIN || sec > DURATION_SECONDS_MAX) {
            throw new IllegalArgumentException(
                    "Duration seconds out of range [" + DURATION_SECONDS_MIN
                            + ", " + DURATION_SECONDS_MAX + "]: " + sec);
        }
        if (nanos < -NANOS_MAX || nanos > NANOS_MAX) {
            throw new IllegalArgumentException(
                    "Duration nanos out of range [-" + NANOS_MAX + ", "
                            + NANOS_MAX + "]: " + nanos);
        }
        // Le signe de nanos doit matcher celui de seconds (sauf si l'un est 0).
        if (sec != 0 && nanos != 0 && (sec > 0) != (nanos > 0)) {
            throw new IllegalArgumentException(
                    "Duration seconds and nanos must have the same sign: "
                            + sec + "s " + nanos + "ns");
        }
    }

    private static String formatFieldMask(FieldMask m) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String path : m.paths()) {
            if (!first) sb.append(',');
            first = false;
            // Conversion snake_case → camelCase on each path segment.
            String[] segments = path.split("\\.", -1);
            for (int i = 0; i < segments.length; i++) {
                if (i > 0) sb.append('.');
                sb.append(Descriptors.toJsonName(segments[i]));
            }
        }
        return sb.toString();
    }

    private static Timestamp parseTimestamp(String s) {
        // Strict RFC 3339: uppercase T, Z suffix (or numeric offset).
        // ISO_INSTANT de Java accepte lowercase via parseFlexible — on rejette explicitement.
        if (s.indexOf('t') >= 0) {
            throw new IllegalArgumentException("Timestamp T must be uppercase: " + s);
        }
        // Z suffix accepted in uppercase only (RFC 3339 §5.6 says 'Z' or '±hh:mm').
        // No lowercase 'z'.
        if (s.indexOf('z') >= 0) {
            throw new IllegalArgumentException("Timestamp Z must be uppercase: " + s);
        }
        // The character 'T' must be present somewhere (RFC 3339 §5.6 date-time).
        if (s.indexOf('T') < 0) {
            throw new IllegalArgumentException("Timestamp missing T separator: " + s);
        }
        Instant instant = DateTimeFormatter.ISO_INSTANT.parse(s, Instant::from);
        Timestamp t = Timestamp.from(instant);
        // Validates the bounds (same as serialization).
        if (t.seconds() < TIMESTAMP_SECONDS_MIN || t.seconds() > TIMESTAMP_SECONDS_MAX) {
            throw new IllegalArgumentException(
                    "Timestamp out of range: " + s);
        }
        return t;
    }

    private static Duration parseDuration(String s) {
        if (!s.endsWith("s")) {
            throw new IllegalArgumentException("Duration must end with 's': " + s);
        }
        String body = s.substring(0, s.length() - 1);
        boolean negative = body.startsWith("-");
        if (negative) body = body.substring(1);
        int dot = body.indexOf('.');
        long sec;
        int nanos = 0;
        if (dot < 0) {
            sec = Long.parseLong(body);
        } else {
            sec = Long.parseLong(body.substring(0, dot));
            String frac = body.substring(dot + 1);
            // Pad to 9 digits or truncate if longer (the first 9).
            nanos = Integer.parseInt((frac + "000000000").substring(0, 9));
        }
        if (negative) { sec = -sec; nanos = -nanos; }
        // Valide les bornes ±315_576_000_000.
        if (sec < DURATION_SECONDS_MIN || sec > DURATION_SECONDS_MAX) {
            throw new IllegalArgumentException("Duration out of range: " + s);
        }
        return new Duration(sec, nanos);
    }

    private static FieldMask parseFieldMask(String s) {
        if (s.isEmpty()) return new FieldMask(List.of());
        // Reverse conversion camelCase → snake_case on each path segment.
        String[] paths = s.split(",", -1);
        List<String> out = new ArrayList<>(paths.length);
        for (String p : paths) {
            // An empty path names no field: skipped, as protobuf-java's FieldMaskUtil does.
            if (!p.isEmpty()) out.add(snakeCasePath(p));
        }
        return new FieldMask(out);
    }

    /** {@code fooBar.bazQux} to {@code foo_bar.baz_qux}: each upper-case letter becomes {@code _} and its lower case. */
    private static String snakeCasePath(String path) {
        StringBuilder buf = new StringBuilder(path.length() + 4);
        for (int j = 0; j < path.length(); j++) {
            char c = path.charAt(j);
            if (Character.isUpperCase(c)) {
                buf.append('_').append(Character.toLowerCase(c));
            } else {
                buf.append(c);
            }
        }
        return buf.toString();
    }

    // ============================================================ Read

    /** Reads a message of {@code type}, the bytes encoded for {@code Any} values counted per document. */
    public static <T> T fromJsonString(Class<T> type, String json) throws IOException {
        return ScopedValue.where(ANY_ENCODING, new AnyEncoding()).call(() -> readDocument(type, json));
    }

    @SuppressWarnings("unchecked")
    private static <T> T readDocument(Class<T> type, String json) throws IOException {
        try (JsonParser parser = Json.createParser(new StringReader(json))) {
            T message = (T) readFrom(type, parser, 0);
            requireEnd(parser);
            return message;
        }
    }

    /**
     * Refuses anything but white space after the document: {@code {...} x} read as the object alone
     * (BUG-20261209-126).
     */
    private static void requireEnd(JsonParser parser) throws IOException {
        try {
            if (parser.hasNext()) {
                throw new IOException("Unexpected content after the JSON document: " + parser.next());
            }
        } catch (jakarta.json.JsonException e) {
            throw new IOException("Unexpected content after the JSON document", e);
        }
    }

    /** Reads a message of {@code type} from the next value of {@code parser}, nested at {@code depth}. */
    private static Object readFrom(Class<?> type, JsonParser parser, int depth) throws IOException {
        if (!parser.hasNext()) {
            throw new IOException("Empty JSON for " + type.getSimpleName());
        }
        JsonParser.Event first = parser.next();
        // WKT: the top-level representation is not an object (except Empty).
        if (isWktClass(type) && type != Empty.class) {
            return readWktValue(type, parser, first, depth);
        }
        if (first != JsonParser.Event.START_OBJECT) {
            throw new IOException("Expected JSON object for " + type.getSimpleName() + ", got " + first);
        }
        if (type == Empty.class) {
            // Consume the END_OBJECT and return the singleton.
            skipToEndObject(parser);
            return Empty.INSTANCE;
        }
        return readMessage(planFor(type), parser, depth);
    }

    private static boolean isWktClass(Class<?> type) {
        return type == Timestamp.class
                || type == Duration.class
                || type == Empty.class
                || type == FieldMask.class
                || type == Any.class
                || type == io.vidocq.jakartaee.champollion.protobuf.wkt.Struct.class
                || type == io.vidocq.jakartaee.champollion.protobuf.wkt.Value.class
                || type == io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue.class
                || type == io.vidocq.jakartaee.champollion.protobuf.wkt.NullValue.class
                || type == Wrappers.DoubleValue.class
                || type == Wrappers.FloatValue.class
                || type == Wrappers.Int64Value.class
                || type == Wrappers.UInt64Value.class
                || type == Wrappers.Int32Value.class
                || type == Wrappers.UInt32Value.class
                || type == Wrappers.BoolValue.class
                || type == Wrappers.StringValue.class
                || type == Wrappers.BytesValue.class;
    }

    private static io.vidocq.jakartaee.champollion.protobuf.wkt.Struct readStructFromObject(JsonParser parser, int depth)
            throws IOException {
        checkDepth(depth);
        java.util.LinkedHashMap<String, io.vidocq.jakartaee.champollion.protobuf.wkt.Value> fields = new java.util.LinkedHashMap<>();
        while (parser.hasNext()) {
            JsonParser.Event e = parser.next();
            if (e == JsonParser.Event.END_OBJECT) break;
            if (e != JsonParser.Event.KEY_NAME) throw new IOException("Expected key, got " + e);
            String key = parser.getString();
            JsonParser.Event ev = parser.next();
            fields.put(key, readValueDynamic(parser, ev, depth + 1));
        }
        return new io.vidocq.jakartaee.champollion.protobuf.wkt.Struct(fields);
    }

    private static io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue readListValueFromArray(JsonParser parser, int depth)
            throws IOException {
        checkDepth(depth);
        java.util.ArrayList<io.vidocq.jakartaee.champollion.protobuf.wkt.Value> values = new java.util.ArrayList<>();
        while (parser.hasNext()) {
            JsonParser.Event e = parser.next();
            if (e == JsonParser.Event.END_ARRAY) break;
            values.add(readValueDynamic(parser, e, depth + 1));
        }
        return new io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue(values);
    }

    /** Parses a JSON value into a Value (dispatch on the JSON event type). */
    private static io.vidocq.jakartaee.champollion.protobuf.wkt.Value readValueDynamic(JsonParser parser, JsonParser.Event v,
                                                                              int depth) throws IOException {
        return switch (v) {
            case VALUE_NULL -> io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofNull();
            case VALUE_TRUE -> io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofBool(true);
            case VALUE_FALSE -> io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofBool(false);
            case VALUE_STRING -> io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofString(parser.getString());
            case VALUE_NUMBER -> io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofNumber(parser.getBigDecimal().doubleValue());
            case START_OBJECT -> io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofStruct(readStructFromObject(parser, depth));
            case START_ARRAY -> io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofList(readListValueFromArray(parser, depth));
            default -> throw new IOException("Unexpected JSON event for Value: " + v);
        };
    }

    private static Object readWktValue(Class<?> type, JsonParser parser, JsonParser.Event v, int depth)
            throws IOException {
        if (type == Any.class) {
            if (v != JsonParser.Event.START_OBJECT) {
                throw new IOException("Expected JSON object for Any, got " + v);
            }
            return readAny(parser, depth);
        }
        if (type == Timestamp.class) {
            requireString(v, "Timestamp");
            return parseTimestamp(parser.getString());
        }
        if (type == Duration.class) {
            requireString(v, "Duration");
            return parseDuration(parser.getString());
        }
        if (type == FieldMask.class) {
            requireString(v, "FieldMask");
            return parseFieldMask(parser.getString());
        }
        if (type == io.vidocq.jakartaee.champollion.protobuf.wkt.Struct.class) {
            if (v != JsonParser.Event.START_OBJECT) {
                throw new IOException("Expected JSON object for Struct, got " + v);
            }
            return readStructFromObject(parser, depth);
        }
        if (type == io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue.class) {
            if (v != JsonParser.Event.START_ARRAY) {
                throw new IOException("Expected JSON array for ListValue, got " + v);
            }
            return readListValueFromArray(parser, depth);
        }
        if (type == io.vidocq.jakartaee.champollion.protobuf.wkt.Value.class) {
            return readValueDynamic(parser, v, depth);
        }
        return readScalarWktValue(type, parser, v);
    }

    /** {@code NullValue} and the wrapper well-known types, read from the bare JSON form of their value. */
    private static Object readScalarWktValue(Class<?> type, JsonParser parser, JsonParser.Event v)
            throws IOException {
        if (type == io.vidocq.jakartaee.champollion.protobuf.wkt.NullValue.class) {
            // Accept any JSON value (the spec says NullValue maps to JSON null, but
            // the other values are also mapped to NULL_VALUE in case of invariant).
            if (v != JsonParser.Event.VALUE_NULL) {
                throw new IOException("Expected JSON null for NullValue, got " + v);
            }
            return io.vidocq.jakartaee.champollion.protobuf.wkt.NullValue.NULL_VALUE;
        }
        if (type == Wrappers.DoubleValue.class) {
            return new Wrappers.DoubleValue(readFloating(parser, v).doubleValue());
        }
        if (type == Wrappers.FloatValue.class) {
            return new Wrappers.FloatValue(readFloating(parser, v).floatValue());
        }
        if (type == Wrappers.Int64Value.class) {
            return new Wrappers.Int64Value(readInt64(parser, v));
        }
        if (type == Wrappers.UInt64Value.class) {
            return new Wrappers.UInt64Value(readUInt64Range(parser, v));
        }
        if (type == Wrappers.Int32Value.class) {
            return new Wrappers.Int32Value(readInt32(parser, v));
        }
        if (type == Wrappers.UInt32Value.class) {
            return new Wrappers.UInt32Value((int) readUInt32Range(parser, v));
        }
        if (type == Wrappers.BoolValue.class) {
            return readBoolValue(v);
        }
        if (type == Wrappers.StringValue.class) {
            requireString(v, "StringValue");
            return new Wrappers.StringValue(parser.getString());
        }
        if (type == Wrappers.BytesValue.class) {
            requireString(v, "BytesValue");
            return new Wrappers.BytesValue(java.util.Base64.getDecoder().decode(parser.getString()));
        }
        throw new IOException("Not a WKT class: " + type);
    }

    private static Wrappers.BoolValue readBoolValue(JsonParser.Event v) throws IOException {
        if (v == JsonParser.Event.VALUE_TRUE) return new Wrappers.BoolValue(true);
        if (v == JsonParser.Event.VALUE_FALSE) return new Wrappers.BoolValue(false);
        throw new IOException("Expected boolean for BoolValue, got " + v);
    }

    /** An unsigned 64-bit value, as a JSON number or string, kept bit for bit in a {@code long}. */
    private static long readUInt64Range(JsonParser parser, JsonParser.Event v) throws IOException {
        java.math.BigDecimal bd = readBigDecimal(parser, v, "uint64");
        java.math.BigInteger bi;
        try {
            bi = bd.toBigIntegerExact();
        } catch (ArithmeticException _) {
            throw new IOException("uint64 expects integer-valued JSON, got " + bd);
        }
        if (bi.signum() < 0 || bi.bitLength() > Long.SIZE) {
            throw new IOException("uint64 out of range: " + bd);
        }
        return bi.longValue();
    }

    private static void requireString(JsonParser.Event v, String wkt) throws IOException {
        if (v != JsonParser.Event.VALUE_STRING) {
            throw new IOException("Expected JSON string for " + wkt + ", got " + v);
        }
    }

    private static long readInt64(JsonParser parser, JsonParser.Event v) throws IOException {
        if (v == JsonParser.Event.VALUE_STRING) return Long.parseLong(parser.getString());
        if (v == JsonParser.Event.VALUE_NUMBER) return parser.getLong();
        throw new IOException("Expected int64 value, got " + v);
    }

    private static int readInt32(JsonParser parser, JsonParser.Event v) throws IOException {
        if (v == JsonParser.Event.VALUE_NUMBER) return parser.getInt();
        if (v == JsonParser.Event.VALUE_STRING) return Integer.parseInt(parser.getString());
        throw new IOException("Expected int32 value, got " + v);
    }

    private static Object readMessage(JsonBindingPlan plan, JsonParser parser, int depth) throws IOException {
        checkDepth(depth);
        Object[] slots = new Object[plan.componentCount];
        boolean[] hasValue = new boolean[plan.componentCount];
        java.util.HashMap<String, String> seenOneofs = new java.util.HashMap<>();
        // Side-channel pour preserver les unknown enum values (proto3 JSON §enum :
        // unmapped integer values are preserved and re-emitted numerically).
        io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.Builder unknownFieldsBuilder =
                plan.unknownFieldsIndex >= 0
                        ? io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.newBuilder()
                        : null;
        Slots target = new Slots(slots, hasValue, unknownFieldsBuilder);

        while (nextKey(parser, "key")) {
            String key = parser.getString();
            FieldBinding fb = fieldFor(plan, key);
            JsonParser.Event v = parser.next();
            if (fb == null) {
                skipValue(parser, v);
            } else if (v == JsonParser.Event.VALUE_NULL) {
                readNull(fb, slots, hasValue);
            } else {
                checkOneof(fb, key, seenOneofs);
                readField(fb, key, parser, v, target, depth + 1);
            }
        }
        fillDefaults(plan, slots, hasValue, unknownFieldsBuilder);
        try {
            return plan.constructor.invokeWithArguments(slots);
        } catch (Throwable t) {
            throw new IOException("Cannot invoke constructor of " + plan.recordType, t);
        }
    }

    /** The field of a JSON member, by its JSON name or else its proto name; null when unknown. */
    private static FieldBinding fieldFor(JsonBindingPlan plan, String key) {
        FieldBinding fb = plan.byJsonName.get(key);
        return fb != null ? fb : plan.byProtoName.get(key);
    }

    /**
     * A JSON null: absent for every type but the WKT Value, where it reads as
     * Value(null_value=NULL_VALUE) (spec §google.protobuf.Value).
     */
    private static void readNull(FieldBinding fb, Object[] slots, boolean[] hasValue) {
        if (fb.elementType == io.vidocq.jakartaee.champollion.protobuf.wkt.Value.class) {
            slots[fb.componentIndex] = io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofNull();
            hasValue[fb.componentIndex] = true;
        }
    }

    private static void fillDefaults(JsonBindingPlan plan, Object[] slots, boolean[] hasValue,
                                     io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.Builder unknownFieldsBuilder) {
        // UnknownFieldSet slot: inject the builder if present (preserve unknown enum + future unknowns).
        if (plan.unknownFieldsIndex >= 0) {
            slots[plan.unknownFieldsIndex] = unknownFieldsBuilder != null
                    ? unknownFieldsBuilder.build()
                    : io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.EMPTY;
        }
        // Fill in proto3 defaults.
        for (int i = 0; i < slots.length; i++) {
            if (!hasValue[i] && i != plan.unknownFieldsIndex) slots[i] = defaultForComponent(plan, i);
        }
    }

    /**
     * Moves to the next member of an object: {@code true} on its key, {@code false} at the end of
     * the object (or of the input); any other event is rejected.
     */
    private static boolean nextKey(JsonParser parser, String what) throws IOException {
        if (!parser.hasNext()) return false;
        JsonParser.Event e = parser.next();
        if (e == JsonParser.Event.END_OBJECT) return false;
        if (e != JsonParser.Event.KEY_NAME) {
            throw new IOException("Expected " + what + ", got " + e);
        }
        return true;
    }

    /** Rejects two property keys from the same oneofGroup. */
    private static void checkOneof(FieldBinding fb, String key, Map<String, String> seenOneofs) throws IOException {
        if (fb.oneofGroup != null && !fb.oneofGroup.isEmpty()) {
            String already = seenOneofs.put(fb.oneofGroup, key);
            if (already != null) {
                throw new IOException("oneof '" + fb.oneofGroup
                        + "': '" + key + "' duplicate, '" + already + "' already set");
            }
        }
    }

    /** The values a message read so far, by component index, and the unknown fields it met (null when unkept). */
    private static final class Slots {
        private final Object[] values;
        private final boolean[] hasValue;
        private final io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.Builder unknownFields;

        Slots(Object[] values, boolean[] hasValue,
              io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.Builder unknownFields) {
            this.values = values;
            this.hasValue = hasValue;
            this.unknownFields = unknownFields;
        }

        void set(int componentIndex, Object value) {
            values[componentIndex] = value;
            hasValue[componentIndex] = true;
        }

        /** Keeps an enum number the type does not declare, when the message keeps unknown fields. */
        void recordUnknownEnum(int fieldNumber, int value) {
            if (unknownFields != null) unknownFields.recordVarint(fieldNumber, value);
        }
    }

    /** Reads the value of a member into {@code slots}; a message it holds is nested at {@code depth}. */
    private static void readField(FieldBinding fb, String key, JsonParser parser, JsonParser.Event v,
                                  Slots slots, int depth) throws IOException {
        if (fb.type == FieldType.MAP) {
            slots.set(fb.componentIndex, readMapField(fb, key, parser, v, depth));
        } else if (fb.repeated) {
            slots.set(fb.componentIndex, readRepeatedField(fb, key, parser, v, slots.unknownFields, depth));
        } else {
            Object scalar = readScalar(fb, parser, v, depth);
            if (scalar instanceof UnknownEnumInt(int value)) {
                slots.recordUnknownEnum(fb.number, value); // the component stays null, defaulted below
            } else {
                slots.set(fb.componentIndex, scalar);
            }
        }
    }

    private static Map<Object, Object> readMapField(FieldBinding fb, String key, JsonParser parser,
                                                    JsonParser.Event v, int depth) throws IOException {
        if (v != JsonParser.Event.START_OBJECT) {
            throw new IOException("Expected object for map field " + key);
        }
        java.util.LinkedHashMap<Object, Object> map = new java.util.LinkedHashMap<>();
        while (nextKey(parser, "map key")) {
            Object mk = parseMapKey(fb.mapKeyType, parser.getString());
            JsonParser.Event ev = parser.next();
            map.put(mk, readMapValue(fb.mapValueType, fb.mapValueClass, parser, ev, depth));
        }
        return map;
    }

    private static List<Object> readRepeatedField(
            FieldBinding fb, String key, JsonParser parser, JsonParser.Event v,
            io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.Builder unknownFieldsBuilder, int depth)
            throws IOException {
        if (v != JsonParser.Event.START_ARRAY) {
            throw new IOException("Expected array for repeated field " + key);
        }
        List<Object> list = new ArrayList<>();
        for (JsonParser.Event next = parser.next(); next != JsonParser.Event.END_ARRAY; next = parser.next()) {
            Object scalar = readScalar(fb, parser, next, depth);
            if (scalar instanceof UnknownEnumInt(int value)) {
                if (unknownFieldsBuilder != null) {
                    unknownFieldsBuilder.recordVarint(fb.number, value);
                }
                // No addition to the list — a Java enum cannot carry an
                // unknown value. The wire/JSON side re-emits via UnknownFieldSet.
            } else {
                list.add(scalar);
            }
        }
        return list;
    }

    private static Object defaultForComponent(JsonBindingPlan plan, int componentIndex) {
        FieldBinding fb = plan.byComponentIndex[componentIndex];
        if (fb != null) return defaultFor(fb);
        // Component without @ProtobufField (e.g. UnknownFieldSet). Default by type.
        Class<?> ct = plan.recordType.getRecordComponents()[componentIndex].getType();
        return ct == io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.class
                ? io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.EMPTY
                : null;
    }

    /** Sentinelle interne pour porter un enum value entier dont la mapping est inconnue. */
    private record UnknownEnumInt(int value) {}

    private static Object readScalar(FieldBinding fb, JsonParser parser, JsonParser.Event v, int depth)
            throws IOException {
        return switch (fb.type) {
            case INT32, SINT32, SFIXED32 -> readInt32Range(parser, v);
            case UINT32, FIXED32 -> (int) readUInt32Range(parser, v);
            case INT64, SINT64, SFIXED64 -> readInt64Range(parser, v);
            case UINT64, FIXED64 -> readUInt64Range(parser, v); // bit-preserving
            case BOOL -> readBoolean(v);
            case FLOAT -> readFloat(parser, v);
            case DOUBLE -> readDouble(parser, v);
            case STRING -> {
                requireJsonString(v, "string");
                yield parser.getString();
            }
            case BYTES -> {
                requireJsonString(v, "base64 string");
                yield Base64.getDecoder().decode(parser.getString());
            }
            case ENUM -> readEnum(fb.elementType, parser, v);
            case MESSAGE -> readMessageValue(fb.elementType, parser, v, depth);
            case MAP -> throw new IOException("MAP type not yet implemented in JSON read scalar branch");
        };
    }

    private static void requireJsonString(JsonParser.Event v, String what) throws IOException {
        if (v != JsonParser.Event.VALUE_STRING) {
            throw new IOException("Expected " + what + ", got " + v);
        }
    }

    private static boolean readBoolean(JsonParser.Event v) throws IOException {
        if (v == JsonParser.Event.VALUE_TRUE) return true;
        if (v == JsonParser.Event.VALUE_FALSE) return false;
        throw new IOException("Expected boolean, got " + v);
    }

    private static float readFloat(JsonParser parser, JsonParser.Event v) throws IOException {
        Number n = readFloating(parser, v);
        float f = n.floatValue();
        // A non-special value that overflows to infinity during the cast = out of range.
        if (Float.isInfinite(f) && !Double.isInfinite(n.doubleValue())) {
            throw new IOException("float JSON value out of range: " + n);
        }
        return f;
    }

    private static double readDouble(JsonParser parser, JsonParser.Event v) throws IOException {
        Number n = readFloating(parser, v);
        double d = n.doubleValue();
        // A BigDecimal outside double range → Double.NEGATIVE/POSITIVE_INFINITY.
        // We reject only if the input was not explicitly "Infinity"/"-Infinity".
        if (Double.isInfinite(d) && n instanceof java.math.BigDecimal) {
            throw new IOException("double JSON value out of range: " + n);
        }
        return d;
    }

    private static Object readEnum(Class<?> enumClass, JsonParser parser, JsonParser.Event v) throws IOException {
        if (v == JsonParser.Event.VALUE_STRING) {
            String name = parser.getString();
            for (Object c : enumClass.getEnumConstants()) {
                if (((Enum<?>) c).name().equals(name)) return c;
            }
            // Proto3 JSON canonical: unknown enum value is tolerated (forward compat).
            return null;
        }
        if (v == JsonParser.Event.VALUE_NUMBER) {
            // Proto3 JSON §enum spec: integer value accepted + unknown
            // value preserved numerically during reserialization. If EnumValueMap
            // does not map it → return UnknownEnumInt(value), which the caller
            // stores in UnknownFieldSet for re-emission.
            int protoValue = parser.getInt();
            Object mapped = EnumValueMap.forClass(enumClass).byValue(protoValue);
            return mapped != null ? mapped : new UnknownEnumInt(protoValue);
        }
        if (v == JsonParser.Event.VALUE_NULL) return null;
        throw new IOException("Expected enum value, got " + v);
    }

    private static Object readMessageValue(Class<?> messageClass, JsonParser parser, JsonParser.Event v, int depth)
            throws IOException {
        // Nested WKT: the value is a scalar (string/number/bool) except Empty.
        if (isWktClass(messageClass) && messageClass != Empty.class) {
            return readWktValue(messageClass, parser, v, depth);
        }
        if (v != JsonParser.Event.START_OBJECT) {
            throw new IOException("Expected message object, got " + v);
        }
        if (messageClass == Empty.class) {
            skipToEndObject(parser);
            return Empty.INSTANCE;
        }
        return readMessage(planFor(messageClass), parser, depth);
    }

    /** Skips the members of an object up to its END_OBJECT (an Empty has none to keep). */
    private static void skipToEndObject(JsonParser parser) {
        boolean end = false;
        while (!end && parser.hasNext()) {
            end = parser.next() == JsonParser.Event.END_OBJECT;
        }
    }

    /** Accepte {@code 1}, {@code 1.0}, {@code 1e5}, {@code "1"} etc.
     * Rejects real fractions and out-of-range INT32 values. */
    private static int readInt32Range(JsonParser parser, JsonParser.Event v) throws IOException {
        java.math.BigDecimal bd = readBigDecimal(parser, v, "int32");
        try {
            java.math.BigInteger bi = bd.toBigIntegerExact();
            if (bi.compareTo(java.math.BigInteger.valueOf(Integer.MIN_VALUE)) < 0
                || bi.compareTo(java.math.BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
                throw new IOException("int32 out of range: " + bd);
            }
            return bi.intValue();
        } catch (ArithmeticException _) {
            throw new IOException("int32 expects integer-valued JSON, got " + bd);
        }
    }

    private static long readUInt32Range(JsonParser parser, JsonParser.Event v) throws IOException {
        java.math.BigDecimal bd = readBigDecimal(parser, v, "uint32");
        try {
            java.math.BigInteger bi = bd.toBigIntegerExact();
            if (bi.signum() < 0
                || bi.compareTo(java.math.BigInteger.valueOf(0xFFFFFFFFL)) > 0) {
                throw new IOException("uint32 out of range: " + bd);
            }
            return bi.longValue();
        } catch (ArithmeticException _) {
            throw new IOException("uint32 expects integer-valued JSON, got " + bd);
        }
    }

    private static long readInt64Range(JsonParser parser, JsonParser.Event v) throws IOException {
        java.math.BigDecimal bd = readBigDecimal(parser, v, "int64");
        try {
            java.math.BigInteger bi = bd.toBigIntegerExact();
            if (bi.compareTo(java.math.BigInteger.valueOf(Long.MIN_VALUE)) < 0
                || bi.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                throw new IOException("int64 out of range: " + bd);
            }
            return bi.longValue();
        } catch (ArithmeticException _) {
            throw new IOException("int64 expects integer-valued JSON, got " + bd);
        }
    }

    // The number limits of champollion-jsonp (BUG-20261203-18): the same system properties and defaults. Declared
    // here too, since this module depends on the public JSON-P API only.
    private static final String MAX_NUMBER_LENGTH = "io.vidocq.champollion.jsonp.maxNumberLength";
    private static final String MAX_BIG_INTEGER_SCALE = "io.vidocq.champollion.jsonp.maxBigIntegerScale";
    private static final int DEFAULT_MAX_NUMBER_LENGTH = 1_000;
    private static final int DEFAULT_MAX_BIG_INTEGER_SCALE = 1_000;

    private static int numberLimit(String property, int fallback) {
        Integer value = Integer.getInteger(property);
        return value == null || value <= 0 ? fallback : value;
    }

    private static java.math.BigDecimal readBigDecimal(JsonParser parser, JsonParser.Event v,
                                                       String typeName) throws IOException {
        java.math.BigDecimal bd = switch (v) {
            case VALUE_NUMBER -> parser.getBigDecimal();
            case VALUE_STRING -> parseBigDecimal(parser.getString(), typeName);
            default -> throw new IOException("Expected " + typeName + "-compatible JSON, got " + v);
        };
        // toBigIntegerExact() expands the scale into digits, on both sides ("1e-1000000000" too).
        int maxScale = numberLimit(MAX_BIG_INTEGER_SCALE, DEFAULT_MAX_BIG_INTEGER_SCALE);
        if (bd.scale() > maxScale || bd.scale() < -maxScale) {
            throw new IOException(typeName + " value out of range: scale " + bd.scale() + ", the limit is " + maxScale
                    + " (system property " + MAX_BIG_INTEGER_SCALE + ")");
        }
        // Early reject: a BigDecimal with an integer part > 20 digits can never
        // represent a uint64 (max 18446744073709551615, 20 digits).
        long integerDigits = (long) bd.precision() - bd.scale();
        if (integerDigits > 20) {
            throw new IOException(typeName + " value out of range (integerDigits=" + integerDigits + ")");
        }
        return bd;
    }

    private static java.math.BigDecimal parseBigDecimal(String s, String typeName) throws IOException {
        int max = numberLimit(MAX_NUMBER_LENGTH, DEFAULT_MAX_NUMBER_LENGTH);
        if (s.length() > max) {
            throw new IOException(typeName + " string longer than " + max + " characters (system property "
                    + MAX_NUMBER_LENGTH + ")");
        }
        try {
            return new java.math.BigDecimal(s);
        } catch (NumberFormatException _) {
            throw new IOException("Cannot parse " + typeName + " from string: " + s);
        }
    }

    private static Number readFloating(JsonParser parser, JsonParser.Event v) throws IOException {
        if (v == JsonParser.Event.VALUE_NUMBER) return parser.getBigDecimal();
        if (v == JsonParser.Event.VALUE_STRING) {
            String s = parser.getString();
            return switch (s) {
                case NAN -> Double.NaN;
                case INFINITY -> Double.POSITIVE_INFINITY;
                case NEGATIVE_INFINITY -> Double.NEGATIVE_INFINITY;
                default -> Double.parseDouble(s);
            };
        }
        throw new IOException("Expected floating-point value, got " + v);
    }

    private static void skipValue(JsonParser parser, JsonParser.Event v) {
        if (v == JsonParser.Event.START_OBJECT || v == JsonParser.Event.START_ARRAY) {
            int depth = 1;
            while (parser.hasNext() && depth > 0) {
                JsonParser.Event next = parser.next();
                if (next == JsonParser.Event.START_OBJECT || next == JsonParser.Event.START_ARRAY) depth++;
                else if (next == JsonParser.Event.END_OBJECT || next == JsonParser.Event.END_ARRAY) depth--;
            }
        }
        // scalar: already consumed by parser.next()
    }

    // ============================================================ Plan

    private static boolean isDefault(FieldBinding fb, Object value) {
        return switch (fb.type) {
            case INT32, UINT32, SINT32, FIXED32, SFIXED32 -> ((int) value) == 0;
            case INT64, UINT64, SINT64, FIXED64, SFIXED64 -> ((long) value) == 0L;
            case BOOL -> !((boolean) value);
            case FLOAT -> ((float) value) == 0.0f;
            case DOUBLE -> ((double) value) == 0.0;
            case STRING -> ((String) value).isEmpty();
            case BYTES -> ((byte[]) value).length == 0;
            case ENUM -> EnumValueMap.forConstant((Enum<?>) value).valueOf((Enum<?>) value) == 0;
            case MESSAGE -> false;
            case MAP -> ((java.util.Map<?, ?>) value).isEmpty();
        };
    }

    private static Object defaultFor(FieldBinding fb) {
        if (fb.repeated) return List.of();
        // explicitPresence + non-primitive type: an absent field remains null
        // (oneof / proto2 EXPLICIT semantics). Consistent with RuntimeBinding.defaultFor.
        if (fb.explicitPresence && !fb.elementType.isPrimitive()) {
            return null;
        }
        return switch (fb.type) {
            case INT32, UINT32, SINT32, FIXED32, SFIXED32 -> 0;
            case INT64, UINT64, SINT64, FIXED64, SFIXED64 -> 0L;
            case BOOL -> false;
            case FLOAT -> 0.0f;
            case DOUBLE -> 0.0;
            case STRING -> "";
            case BYTES -> new byte[0];
            case ENUM -> fb.elementType.getEnumConstants()[0];
            case MESSAGE -> null;
            case MAP -> new java.util.LinkedHashMap<>();
        };
    }

    private static JsonBindingPlan planFor(Class<?> type) {
        return PLANS.get(type);
    }

    private static JsonBindingPlan buildPlan(Class<?> type) {
        if (!type.isRecord()) {
            throw new IllegalArgumentException(type + " is not a record");
        }
        RecordComponent[] components = type.getRecordComponents();
        Class<?>[] componentTypes = new Class<?>[components.length];
        MethodHandles.Lookup lookup = lookupFor(type);
        List<FieldBinding> fields = new ArrayList<>();
        Map<String, FieldBinding> byJsonName = new HashMap<>();
        Map<String, FieldBinding> byProtoName = new HashMap<>();
        FieldBinding[] byComponentIndex = new FieldBinding[components.length];
        int unknownFieldsIndex = -1;
        MethodHandle unknownFieldsGetter = null;

        for (int i = 0; i < components.length; i++) {
            RecordComponent rc = components[i];
            componentTypes[i] = rc.getType();
            ProtobufField pf = rc.getAnnotation(ProtobufField.class);
            if (rc.getType() == io.vidocq.jakartaee.champollion.protobuf.UnknownFieldSet.class
                    && "unknownFields".equals(rc.getName())) {
                unknownFieldsIndex = i;
                unknownFieldsGetter = unreflectAccessor(lookup, rc);
            } else if (pf != null) {
                FieldBinding fb = fieldBinding(pf, rc, i, unreflectAccessor(lookup, rc));
                fields.add(fb);
                byJsonName.put(fb.jsonName, fb);
                byProtoName.put(fb.protoName, fb);
                byComponentIndex[i] = fb;
            }
        }
        fields.sort((a, b) -> Integer.compare(a.number, b.number));

        MethodHandle constructor;
        try {
            constructor = lookup.findConstructor(type, MethodType.methodType(void.class, componentTypes));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw new IllegalStateException("cannot find canonical ctor for " + type, e);
        }

        return new JsonBindingPlan(type, fields, byJsonName, byProtoName, byComponentIndex,
                constructor, components.length, unknownFieldsIndex, unknownFieldsGetter);
    }

    private static MethodHandles.Lookup lookupFor(Class<?> type) {
        try {
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup());
        } catch (IllegalAccessException _) {
            // A public record in a module that does not open its package: its accessors and
            // canonical constructor are public, publicLookup reaches them.
            return MethodHandles.publicLookup();
        }
    }

    private static MethodHandle unreflectAccessor(MethodHandles.Lookup lookup, RecordComponent rc) {
        try {
            return lookup.unreflect(rc.getAccessor());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot access accessor for " + rc.getName(), e);
        }
    }

    private static FieldBinding fieldBinding(ProtobufField pf, RecordComponent rc, int componentIndex,
                                             MethodHandle getter) {
        boolean isMap = pf.type() == FieldType.MAP;
        boolean repeated = !isMap && List.class.isAssignableFrom(rc.getType());
        Class<?> element;
        if (isMap) {
            element = java.util.Map.class;
        } else if (repeated) {
            element = resolveListElement(rc);
        } else {
            element = rc.getType();
        }
        return new FieldBinding(pf, rc, repeated, element, componentIndex, getter);
    }

    /** Parse une key JSON string en typed key selon mapKeyType. */
    private static Object parseMapKey(FieldType type, String s) throws IOException {
        return switch (type) {
            case BOOL -> Boolean.parseBoolean(s);
            case STRING -> s;
            case INT32, SINT32, SFIXED32 -> Integer.parseInt(s);
            case UINT32, FIXED32 -> {
                long raw = Long.parseLong(s);
                if (raw < 0L || raw > 0xFFFFFFFFL) throw new IOException("uint32 key out of range: " + s);
                yield (int) raw;
            }
            case INT64, SINT64, SFIXED64 -> Long.parseLong(s);
            case UINT64, FIXED64 -> Long.parseUnsignedLong(s);
            default -> throw new IOException("Unsupported map key type: " + type);
        };
    }

    /** Reads a JSON map value by its mapValueType; a message value is nested at {@code depth}. */
    private static Object readMapValue(FieldType type, Class<?> messageClass,
                                       JsonParser parser, JsonParser.Event v, int depth) throws IOException {
        if (v == JsonParser.Event.VALUE_NULL) return null;
        return switch (type) {
            case BOOL -> v == JsonParser.Event.VALUE_TRUE;
            case INT32, SINT32, SFIXED32 -> parser.getInt();
            case UINT32, FIXED32 -> {
                long raw = v == JsonParser.Event.VALUE_STRING
                        ? Long.parseLong(parser.getString()) : parser.getLong();
                if (raw < 0L || raw > 0xFFFFFFFFL) throw new IOException("uint32 value out of range");
                yield (int) raw;
            }
            case INT64, SINT64, SFIXED64 -> {
                if (v == JsonParser.Event.VALUE_STRING) yield Long.parseLong(parser.getString());
                yield parser.getLong();
            }
            case UINT64, FIXED64 -> {
                if (v == JsonParser.Event.VALUE_STRING) yield Long.parseUnsignedLong(parser.getString());
                yield Long.parseUnsignedLong(parser.getValue().toString());
            }
            case FLOAT -> parser.getBigDecimal().floatValue();
            case DOUBLE -> parser.getBigDecimal().doubleValue();
            case STRING -> parser.getString();
            case BYTES -> java.util.Base64.getDecoder().decode(parser.getString());
            case ENUM -> readMapEnumValue(messageClass, parser, v);
            case MESSAGE -> readMapMessageValue(messageClass, parser, v, depth);
            case MAP -> throw new IOException("Nested MAP is forbidden");
        };
    }

    /** An enum map value by its name; an unknown name, or any other JSON value, reads as {@code null}. */
    private static Object readMapEnumValue(Class<?> enumClass, JsonParser parser, JsonParser.Event v) {
        if (v != JsonParser.Event.VALUE_STRING || enumClass == null || !enumClass.isEnum()) return null;
        String name = parser.getString();
        for (Object c : enumClass.getEnumConstants()) {
            if (((Enum<?>) c).name().equals(name)) return c;
        }
        return null;
    }

    /** A message map value: a well-known type in its own JSON form, as the writer emits it, else an object. */
    private static Object readMapMessageValue(Class<?> messageClass, JsonParser parser, JsonParser.Event v,
                                              int depth) throws IOException {
        if (messageClass == null) throw new IOException("Map value MESSAGE without class");
        if (isWktClass(messageClass) && messageClass != Empty.class) {
            return readWktValue(messageClass, parser, v, depth);
        }
        if (v != JsonParser.Event.START_OBJECT) throw new IOException("Expected message object");
        return readMessage(planFor(messageClass), parser, depth);
    }

    private static Class<?> resolveListElement(RecordComponent rc) {
        Type generic = rc.getGenericType();
        if (generic instanceof ParameterizedType pt && pt.getActualTypeArguments()[0] instanceof Class<?> c) {
            return c;
        }
        throw new IllegalArgumentException("Cannot resolve List element type for " + rc.getName());
    }

    // equals and hashCode below compare the record type alone: the array derived from it takes no part.
    @SuppressWarnings("ArrayRecordComponent")
    record JsonBindingPlan(Class<?> recordType,
                           List<FieldBinding> fields,
                           Map<String, FieldBinding> byJsonName,
                           Map<String, FieldBinding> byProtoName,
                           FieldBinding[] byComponentIndex,
                           MethodHandle constructor,
                           int componentCount,
                           int unknownFieldsIndex,
                           MethodHandle unknownFieldsGetter) {

        // A plan is derived from its record type alone, and is cached once per type:
        // the type identifies it, the array derived from it adds nothing.
        @Override
        public boolean equals(Object o) {
            return o instanceof JsonBindingPlan other && recordType == other.recordType;
        }

        @Override
        public int hashCode() {
            return recordType.hashCode();
        }

        @Override
        public String toString() {
            return "JsonBindingPlan[" + recordType.getName() + "]";
        }
    }

    static final class FieldBinding {
        final int number;
        final FieldType type;
        final boolean repeated;
        final boolean explicitPresence;
        final String oneofGroup;
        final Class<?> elementType;
        final int componentIndex;
        final MethodHandle getter;
        final String protoName;
        final String jsonName;
        final FieldType mapKeyType;
        final FieldType mapValueType;
        final Class<?> mapValueClass;

        /** Binds the record component {@code rc} from its {@code @ProtobufField}. */
        FieldBinding(ProtobufField pf, RecordComponent rc, boolean repeated, Class<?> elementType,
                     int componentIndex, MethodHandle getter) {
            this.number = pf.number();
            this.type = pf.type();
            this.repeated = repeated;
            this.explicitPresence = pf.explicitPresence();
            this.oneofGroup = pf.oneofGroup();
            this.elementType = elementType;
            this.componentIndex = componentIndex;
            this.getter = getter;
            this.protoName = rc.getName();
            this.jsonName = Descriptors.toJsonName(rc.getName());
            boolean isMap = pf.type() == FieldType.MAP;
            this.mapKeyType = isMap ? pf.mapKey() : null;
            this.mapValueType = isMap ? pf.mapValue() : null;
            this.mapValueClass = isMap ? resolveMapValue(rc) : null;
        }

        private static Class<?> resolveMapValue(RecordComponent rc) {
            Type generic = rc.getGenericType();
            if (generic instanceof ParameterizedType pt) {
                Type[] args = pt.getActualTypeArguments();
                if (args.length >= 2 && args[1] instanceof Class<?> c) return c;
            }
            return Object.class;
        }
    }
}
