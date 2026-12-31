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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.champollion.protobuf.wkt.Any;
import io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Value;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * A singular embedded message is parsed in place, under the recursion limit of its stream
 * (BUG-20261204-10): it is neither buffered nor parsed on a fresh stream whose depth starts at 0.
 */
class NestingDepthTest {

    @SuppressWarnings("ArrayRecordComponent") // a bytes field is a byte[]; the record is never compared
    @ProtobufMessage
    public record Node(
            @ProtobufField(number = 1, type = FieldType.MESSAGE) Node child,
            @ProtobufField(number = 2, type = FieldType.INT32) int a,
            @ProtobufField(number = 3, type = FieldType.INT32) int b,
            @ProtobufField(number = 4, type = FieldType.BYTES) byte[] payload) {

        static Node leaf(int a, int b) {
            return new Node(null, a, b, new byte[0]);
        }

        static Node wrap(Node child) {
            return new Node(child, 0, 0, new byte[0]);
        }
    }

    /** A message holding an {@code Any}, which may hold a Holder again. */
    @ProtobufMessage("champollion.test.Holder")
    public record Holder(
            @ProtobufField(number = 1, type = FieldType.MESSAGE) Any any,
            @ProtobufField(number = 2, type = FieldType.INT32) int x) {}

    static {
        io.vidocq.jakartaee.champollion.protobuf.wkt.TypeRegistry.register(Holder.class);
    }

    /** A chain of {@code depth} singular messages below the top one, the innermost carrying {@code payload}. */
    private static Node chain(int depth, byte[] payload) {
        Node n = new Node(null, 0, 0, payload);
        for (int i = 0; i < depth; i++) n = Node.wrap(n);
        return n;
    }

    private static int depthOf(Node n) {
        int depth = 0;
        for (Node c = n.child(); c != null; c = c.child()) depth++;
        return depth;
    }

    private static Node parseArray(byte[] bytes) throws IOException {
        return Protobuf.parser(Node.class).parseFrom(bytes);
    }

    private static Node parseStream(byte[] bytes) throws IOException {
        return Protobuf.parser(Node.class).parseFrom(new ByteArrayInputStream(bytes));
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] out = new byte[first.length + second.length];
        System.arraycopy(first, 0, out, 0, first.length);
        System.arraycopy(second, 0, out, first.length, second.length);
        return out;
    }

    @Nested
    @DisplayName("Recursion limit on singular embedded messages")
    class RecursionLimit {

        @Test
        void a_chain_at_the_limit_parses() throws IOException {
            byte[] bytes = Protobuf.toByteArray(chain(CodedInputStream.DEFAULT_RECURSION_LIMIT, new byte[] {7}));
            assertEquals(CodedInputStream.DEFAULT_RECURSION_LIMIT, depthOf(parseArray(bytes)));
            assertEquals(CodedInputStream.DEFAULT_RECURSION_LIMIT, depthOf(parseStream(bytes)));
        }

        @Test
        void a_chain_past_the_limit_is_rejected_from_an_array() {
            byte[] bytes = Protobuf.toByteArray(chain(CodedInputStream.DEFAULT_RECURSION_LIMIT + 1, new byte[0]));
            MalformedProtobufException e = assertThrows(MalformedProtobufException.class, () -> parseArray(bytes));
            assertTrue(e.getMessage().contains("too many levels of nesting"), e.getMessage());
        }

        @Test
        void a_chain_past_the_limit_is_rejected_from_a_stream() {
            byte[] bytes = Protobuf.toByteArray(chain(CodedInputStream.DEFAULT_RECURSION_LIMIT + 1, new byte[0]));
            MalformedProtobufException e = assertThrows(MalformedProtobufException.class, () -> parseStream(bytes));
            assertTrue(e.getMessage().contains("too many levels of nesting"), e.getMessage());
        }

        @Test
        void a_deep_chain_fails_with_the_limit_not_a_stack_overflow() {
            byte[] bytes = Protobuf.toByteArray(chain(1_000, new byte[0]));
            assertThrows(MalformedProtobufException.class, () -> parseArray(bytes));
        }

        @Test
        void a_raised_limit_lets_a_deeper_chain_through() throws IOException {
            byte[] bytes = Protobuf.toByteArray(chain(150, new byte[0]));
            CodedInputStream in = CodedInputStream.newInstance(bytes);
            in.setRecursionLimit(150);
            assertEquals(150, depthOf(Protobuf.parser(Node.class).parseFrom(in)));
        }

        @Test
        void a_value_nested_through_list_value_counts_each_message() throws IOException {
            // Value -> ListValue -> Value: two levels per JSON array, as in protobuf-java.
            Value within = nestedValue(49);
            assertEquals(within, Protobuf.parser(Value.class).parseFrom(Protobuf.toByteArray(within)));

            byte[] past = Protobuf.toByteArray(nestedValue(51));
            assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Value.class).parseFrom(past));
        }

        private static Value nestedValue(int levels) {
            Value v = Value.ofNumber(1);
            for (int i = 0; i < levels; i++) v = Value.ofList(new ListValue(List.of(v)));
            return v;
        }
    }

    @Nested
    @DisplayName("Memory of a deep chain")
    class Memory {

        @Test
        void a_deep_chain_allocates_near_its_size() throws IOException {
            byte[] payload = new byte[128 * 1024];
            byte[] bytes = Protobuf.toByteArray(chain(50, payload));
            for (int i = 0; i < 3; i++) parseArray(bytes);
            long allocated = allocatedBy(() -> {
                try {
                    parseArray(bytes);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            // Buffering each level copied the rest of the message three times: about 150 times its size here.
            assertTrue(allocated < 3L * bytes.length,
                    "parsing " + bytes.length + " bytes nested 50 levels allocated " + allocated + " bytes");
        }

        /** Bytes the current thread allocates in {@code call}; reflection, as the module reads no management module. */
        private static long allocatedBy(Runnable call) {
            try {
                Object threads = Class.forName("java.lang.management.ManagementFactory")
                        .getMethod("getThreadMXBean").invoke(null);
                Method allocated = Class.forName("com.sun.management.ThreadMXBean")
                        .getMethod("getCurrentThreadAllocatedBytes");
                long before = (Long) allocated.invoke(threads);
                call.run();
                return (Long) allocated.invoke(threads) - before;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("com.sun.management.ThreadMXBean is not available", e);
            }
        }
    }

    @Nested
    @DisplayName("Proto3 merge of a singular message that occurs twice")
    class Merge {

        @Test
        void the_second_occurrence_merges_into_the_first() throws IOException {
            byte[] first = Protobuf.toByteArray(Node.wrap(Node.leaf(1, 0)));
            byte[] second = Protobuf.toByteArray(Node.wrap(Node.leaf(0, 2)));
            byte[] merged = concat(first, second);
            for (Node n : List.of(parseArray(merged), parseStream(merged))) {
                assertEquals(1, n.child().a());
                assertEquals(2, n.child().b());
            }
        }

        @Test
        void a_merge_reaches_the_messages_nested_in_the_field() throws IOException {
            byte[] first = Protobuf.toByteArray(Node.wrap(Node.wrap(new Node(null, 1, 0, new byte[] {9}))));
            byte[] second = Protobuf.toByteArray(Node.wrap(Node.wrap(Node.leaf(0, 2))));
            Node n = parseArray(concat(first, second));
            Node inner = n.child().child();
            assertEquals(1, inner.a());
            assertEquals(2, inner.b());
            assertArrayEquals(new byte[] {9}, inner.payload());
            assertNull(inner.child());
        }

        @Test
        void a_oneof_member_read_again_after_a_sibling_starts_afresh() throws IOException {
            byte[] list1 = Protobuf.toByteArray(Value.ofList(new ListValue(List.of(Value.ofNumber(1)))));
            byte[] number = Protobuf.toByteArray(Value.ofNumber(5));
            byte[] list2 = Protobuf.toByteArray(Value.ofList(new ListValue(List.of(Value.ofNumber(2)))));

            Value merged = Protobuf.parser(Value.class).parseFrom(concat(list1, list2));
            assertEquals(List.of(Value.ofNumber(1), Value.ofNumber(2)), merged.listValue().values());

            Value reset = Protobuf.parser(Value.class).parseFrom(concat(concat(list1, number), list2));
            assertEquals(List.of(Value.ofNumber(2)), reset.listValue().values());
            assertNull(reset.numberValue());
        }
    }

    @Nested
    @DisplayName("JSON nesting")
    class Json {

        @Test
        void a_message_nested_at_the_limit_parses() {
            String json = nestedNodeJson(CodedInputStream.DEFAULT_RECURSION_LIMIT);
            assertEquals(CodedInputStream.DEFAULT_RECURSION_LIMIT, depthOf(ProtobufJson.fromJson(Node.class, json)));
        }

        @Test
        void a_message_nested_past_the_limit_is_rejected() {
            String json = nestedNodeJson(CodedInputStream.DEFAULT_RECURSION_LIMIT + 1);
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Node.class, json));
        }

        @Test
        void a_deep_value_array_fails_with_the_limit_not_a_stack_overflow() {
            String json = "[".repeat(20_000) + "]".repeat(20_000);
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Value.class, json));
        }

        @Test
        void a_deep_struct_fails_with_the_limit_not_a_stack_overflow() {
            String json = "{\"a\":".repeat(20_000) + "1" + "}".repeat(20_000);
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Value.class, json));
        }

        @Test
        void a_shallow_value_still_parses() {
            Value v = ProtobufJson.fromJson(Value.class, "[[1, {\"a\": [true]}]]");
            assertEquals(1.0, v.listValue().values().getFirst().listValue().values().getFirst().numberValue());
        }

        @Test
        void a_deep_any_fails_with_the_limit_not_a_stack_overflow() {
            String open = "{\"@type\":\"type.googleapis.com/google.protobuf.Any\",\"value\":";
            String json = open.repeat(50_000) + "{}" + "}".repeat(50_000);
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Any.class, json));
        }

        @Test
        void a_deep_value_in_an_any_fails_before_the_object_is_built() {
            // The Any object is buffered to read @type first: building it must be bounded too.
            String any = "{\"@type\":\"type.googleapis.com/google.protobuf.Value\",\"value\":"
                    + "[".repeat(50_000) + "]".repeat(50_000) + "}";
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Any.class, any));
            String holder = "{\"any\":" + any + "}";
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Holder.class, holder));
        }

        @Test
        void a_deep_unknown_member_of_an_any_fails_before_the_object_is_built() {
            String any = "{\"@type\":\"type.googleapis.com/champollion.test.Holder\",\"unknown\":"
                    + "{\"a\":".repeat(50_000) + "1" + "}".repeat(50_000) + "}";
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Any.class, any));
        }

        @Test
        void an_any_and_the_message_it_holds_count_one_level() {
            // protobuf-java-util accepts 100 hops of a message holding an Any that holds it again.
            Holder within = ProtobufJson.fromJson(Holder.class, holderChain(CodedInputStream.DEFAULT_RECURSION_LIMIT));
            assertTrue(within.any().type_url().endsWith("/champollion.test.Holder"), within.any().type_url());

            String past = holderChain(CodedInputStream.DEFAULT_RECURSION_LIMIT + 1);
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Holder.class, past));
        }

        @Test
        void writing_an_any_chain_the_reader_accepts_succeeds() {
            // The writer bounds the Any it unpacks as the reader does: an Any and the message it holds, one level.
            String json = holderChain(CodedInputStream.DEFAULT_RECURSION_LIMIT);
            Holder within = ProtobufJson.fromJson(Holder.class, json);
            assertEquals(json, ProtobufJson.toJson(within));
        }

        @Test
        void writing_an_any_chain_past_the_limit_is_rejected() {
            Holder past = binaryHolderChain(CodedInputStream.DEFAULT_RECURSION_LIMIT + 1);
            UncheckedIOException e = assertThrows(UncheckedIOException.class, () -> ProtobufJson.toJson(past));
            assertTrue(e.getMessage().contains("too many levels of nesting"), e.getMessage());
        }

        @Test
        void writing_deeply_nested_any_fails_with_the_limit_not_a_stack_overflow() throws IOException {
            // Parsing it costs little: the value of an Any is bytes, unpacked only to write it as JSON.
            Any deep = Protobuf.parser(Any.class).parseFrom(nestedAnyBytes(20_000));
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.toJson(deep));
            Holder holder = new Holder(deep, 0);
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.toJson(holder));
        }

        @Test
        void writing_well_known_types_nested_in_any_counts_their_value_one_level_down() throws IOException {
            // An Any holding an Any writes the inner one as its "value": one level further down, as the reader reads it.
            // The top Any is at level 0, so limit + 1 of them reach the limit.
            int limit = CodedInputStream.DEFAULT_RECURSION_LIMIT;
            Any within = Protobuf.parser(Any.class).parseFrom(nestedAnyBytes(limit + 1));
            Any read = ProtobufJson.fromJson(Any.class, ProtobufJson.toJson(within));
            assertEquals(within.type_url(), read.type_url());
            assertArrayEquals(within.value(), read.value());

            Any past = Protobuf.parser(Any.class).parseFrom(nestedAnyBytes(limit + 2));
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.toJson(past));
        }

        /** A Holder whose Any holds a Holder, {@code hops} times, built in binary; the innermost Holder sets x. */
        private static Holder binaryHolderChain(int hops) {
            Holder h = new Holder(null, 1);
            for (int i = 0; i < hops; i++) {
                h = new Holder(new Any("type.googleapis.com/champollion.test.Holder", Protobuf.toByteArray(h)), 0);
            }
            return h;
        }

        @Test
        void writing_an_any_chain_that_copies_a_large_payload_at_every_level_is_rejected() throws IOException {
            // 2 MB on the wire: each level unpacks a value that copies every level below it, so writing the chain
            // whole would keep about 200 MB live.
            Any amplified = Protobuf.parser(Any.class).parseFrom(wrapInAnys(opaqueAny(2 << 20), 98));
            UncheckedIOException e = assertThrows(UncheckedIOException.class, () -> ProtobufJson.toJson(amplified));
            assertTrue(e.getMessage().contains("unpack"), e.getMessage());
        }

        @Test
        void writing_a_large_payload_in_a_few_any_round_trips() throws IOException {
            for (int wrappers : new int[] {0, 3}) {
                Any any = Protobuf.parser(Any.class).parseFrom(wrapInAnys(opaqueAny(2 << 20), wrappers));
                Any read = ProtobufJson.fromJson(Any.class, ProtobufJson.toJson(any));
                assertArrayEquals(any.value(), read.value());
            }
        }

        /** An Any of a type no registry knows, holding {@code size} bytes: written as base64, never unpacked. */
        private static byte[] opaqueAny(int size) {
            byte[] payload = new byte[size];
            java.util.Arrays.fill(payload, (byte) 7);
            return Protobuf.toByteArray(new Any("type.googleapis.com/champollion.test.Opaque", payload));
        }

        /** An Any holding an Any, {@code anys} of them, the innermost one empty. */
        private static byte[] nestedAnyBytes(int anys) throws IOException {
            return wrapInAnys(new byte[0], anys - 1);
        }

        /**
         * {@code inner}, the bytes of an Any, wrapped in {@code wrappers} Any, encoded from the inside out in one
         * pass: building it message by message would copy the bytes at every level.
         */
        private static byte[] wrapInAnys(byte[] inner, int wrappers) throws IOException {
            byte[] url = "type.googleapis.com/google.protobuf.Any".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.util.ArrayDeque<byte[]> prefixes = new java.util.ArrayDeque<>();
            int size = inner.length;
            for (int i = 0; i < wrappers; i++) {
                java.io.ByteArrayOutputStream prefix = new java.io.ByteArrayOutputStream();
                CodedOutputStream out = CodedOutputStream.newInstance(prefix);
                out.writeBytes(1, url);
                if (size > 0) { // the empty value of the innermost Any is not written, as proto3 omits it
                    out.writeTag(2, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                    out.writeRawVarint32(size);
                }
                out.flush();
                prefixes.push(prefix.toByteArray());
                size += prefix.size();
            }
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream(size);
            for (byte[] p : prefixes) all.write(p);
            all.write(inner);
            return all.toByteArray();
        }

        /** A Holder whose Any holds a Holder, {@code hops} times; the innermost Holder sets x. */
        private static String holderChain(int hops) {
            String hop = "\"any\":{\"@type\":\"type.googleapis.com/champollion.test.Holder\",";
            return "{" + hop.repeat(hops) + "\"x\":1" + "}".repeat(hops) + "}";
        }

        private static String nestedNodeJson(int depth) {
            return "{\"child\":".repeat(depth) + "{\"a\":1}" + "}".repeat(depth);
        }
    }
}
