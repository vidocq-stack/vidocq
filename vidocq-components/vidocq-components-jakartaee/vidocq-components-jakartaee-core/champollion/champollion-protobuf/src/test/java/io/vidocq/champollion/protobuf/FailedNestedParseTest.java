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
package io.vidocq.champollion.protobuf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A nested parse that fails gives back the recursion depth and the limit it took, and a map entry checks the wire
 * types of its key and value (BUG-20261209-127).
 */
class FailedNestedParseTest {

    @ProtobufMessage
    public record Node(
            @ProtobufField(number = 1, type = FieldType.MESSAGE) Node child,
            @ProtobufField(number = 2, type = FieldType.INT32) int a,
            @ProtobufField(number = 3, type = FieldType.MESSAGE) List<Node> children) {

        static Node chain(int depth, boolean repeated) {
            Node n = new Node(null, 1, List.of());
            for (int i = 0; i < depth; i++) n = repeated ? new Node(null, 0, List.of(n)) : new Node(n, 0, List.of());
            return n;
        }
    }

    @ProtobufMessage
    public record Keyed(
            @ProtobufField(number = 1, type = FieldType.MAP, mapKey = FieldType.INT32,
                    mapValue = FieldType.STRING) Map<Integer, String> byNumber,
            @ProtobufField(number = 2, type = FieldType.MAP, mapKey = FieldType.STRING,
                    mapValue = FieldType.STRING) Map<String, String> byName,
            @ProtobufField(number = 3, type = FieldType.MAP, mapKey = FieldType.INT32,
                    mapValue = FieldType.MESSAGE) Map<Integer, Node> nodes) {}

    /** The bytes of {@code node} whose innermost {@code a = 1} is sent with the FIXED32 wire type. */
    private static byte[] withBadLeaf(Node node) {
        byte[] bytes = Protobuf.toByteArray(node);
        int last = bytes.length - 2; // the innermost message ends with field 2: 0x10 0x01
        assertEquals(0x10, bytes[last]);
        bytes[last] = (byte) WireFormat.makeTag(2, WireFormat.WIRETYPE_FIXED32);
        return bytes;
    }

    private static byte[] delimited(byte[]... messages) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        for (byte[] m : messages) {
            out.writeRawVarint32(m.length);
            out.writeRawBytes(m, 0, m.length);
        }
        out.flush();
        return bytes.toByteArray();
    }

    /** Reads the next length-delimited message, expecting it to fail, and goes on after it. */
    private static void skipBadMessage(CodedInputStream in) throws IOException {
        int old = in.pushLimit(in.readRawVarint32());
        try {
            assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Node.class).parseFrom(in));
            in.skipRawBytes(in.getBytesUntilLimit());
        } finally {
            in.popLimit(old);
        }
    }

    private static Node readGoodMessage(CodedInputStream in) throws IOException {
        int old = in.pushLimit(in.readRawVarint32());
        try {
            return Protobuf.parser(Node.class).parseFrom(in);
        } finally {
            in.popLimit(old);
        }
    }

    @Test
    void a_failed_nested_parse_gives_back_its_depth_and_limits() throws IOException {
        int limit = CodedInputStream.DEFAULT_RECURSION_LIMIT;
        for (boolean repeated : new boolean[] {false, true}) {
            // A message failing 50 levels down, then one at the limit, read on from the same stream.
            byte[] stream = delimited(withBadLeaf(Node.chain(50, repeated)),
                    Protobuf.toByteArray(Node.chain(limit, repeated)));
            for (CodedInputStream in : List.of(CodedInputStream.newInstance(stream),
                    CodedInputStream.newInstance(new ByteArrayInputStream(stream)))) {
                skipBadMessage(in);
                assertEquals(Node.chain(limit, repeated), readGoodMessage(in), "repeated: " + repeated);
                assertEquals(0, in.recursionDepth);
            }
        }
    }

    @Test
    void a_failed_map_value_gives_back_its_depth() throws IOException {
        byte[] bad = withBadLeaf(Node.chain(20, false));
        Keyed keyed = new Keyed(Map.of(), Map.of(), Map.of(1, Node.chain(20, false)));
        byte[] good = Protobuf.toByteArray(keyed);
        byte[] badKeyed = good.clone();
        System.arraycopy(bad, 0, badKeyed, badKeyed.length - bad.length, bad.length);
        CodedInputStream in = CodedInputStream.newInstance(badKeyed);
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Keyed.class).parseFrom(in));
        assertEquals(0, in.recursionDepth);
    }

    /** One entry of map field {@code field}: {@code entry} as its raw bytes. */
    private static byte[] mapEntry(int field, int... entry) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeTag(field, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        out.writeRawVarint32(entry.length);
        for (int b : entry) out.writeRawVarint32(b);
        out.flush();
        return bytes.toByteArray();
    }

    @Test
    void a_map_value_of_the_wrong_wire_type_is_refused() throws IOException {
        // key 1 (VARINT), then field 2 as a VARINT holding 2, then "AB": read as the string value "AB".
        byte[] bytes = mapEntry(1, 0x08, 0x01, 0x10, 0x02, 'A', 'B');
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Keyed.class).parseFrom(bytes));
        // A message value as a VARINT 0: read as an empty message.
        byte[] message = mapEntry(3, 0x08, 0x01, 0x10, 0x00);
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Keyed.class).parseFrom(message));
    }

    @Test
    void a_map_key_of_the_wrong_wire_type_is_refused() throws IOException {
        // field 1 as a VARINT holding 2, then "AB": read as the string key "AB"; value "C".
        byte[] bytes = mapEntry(2, 0x08, 0x02, 'A', 'B', 0x12, 0x01, 'C');
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Keyed.class).parseFrom(bytes));
    }

    @Test
    void well_formed_map_entries_still_read() throws IOException {
        Keyed keyed = new Keyed(Map.of(1, "one"), Map.of("k", "v"), Map.of(2, Node.chain(3, false)));
        assertEquals(keyed, Protobuf.parser(Keyed.class).parseFrom(Protobuf.toByteArray(keyed)));
    }
}
