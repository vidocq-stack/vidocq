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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * An unknown group is skipped without recursion, under the recursion limit of its stream, and kept as one group of
 * its own field number: the fields inside it are never taken for fields of the message (BUG-20261205-88).
 */
class UnknownGroupTest {

    private static final int GROUP = 99;

    @ProtobufMessage
    public record Known(
            @ProtobufField(number = 1, type = FieldType.STRING) String name,
            UnknownFieldSet unknownFields
    ) implements Message {}

    @ProtobufMessage
    public record Plain(@ProtobufField(number = 1, type = FieldType.STRING) String name) {}

    @ProtobufMessage
    public record Outer(@ProtobufField(number = 1, type = FieldType.MESSAGE) Known inner) {}

    /** {@code name} as field 1, then group 99 holding {@code 1: "admin"}. */
    private static byte[] nameThenGroupHidingAName() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeString(1, "alice");
        out.writeTag(GROUP, WireFormat.WIRETYPE_START_GROUP);
        out.writeString(1, "admin");
        out.writeTag(GROUP, WireFormat.WIRETYPE_END_GROUP);
        out.flush();
        return bytes.toByteArray();
    }

    /** {@code levels} groups of field 99 nested in one another, then their end tags. */
    private static byte[] nestedGroups(int levels, boolean closed) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        for (int i = 0; i < levels; i++) out.writeTag(GROUP, WireFormat.WIRETYPE_START_GROUP);
        if (closed) {
            out.writeInt32(2, 7);
            for (int i = 0; i < levels; i++) out.writeTag(GROUP, WireFormat.WIRETYPE_END_GROUP);
        }
        out.flush();
        return bytes.toByteArray();
    }

    @Test
    void a_field_hidden_in_an_unknown_group_does_not_override_the_known_one() throws IOException {
        Known first = Protobuf.parser(Known.class).parseFrom(nameThenGroupHidingAName());
        assertEquals("alice", first.name());
        assertNull(first.unknownFields().get(1), "the field inside the group is no field of the message");

        Known second = Protobuf.parser(Known.class).parseFrom(first.toByteArray());
        assertEquals("alice", second.name());
        assertEquals(first.unknownFields(), second.unknownFields());
    }

    @Test
    void an_unknown_group_is_written_back_unchanged() throws IOException {
        byte[] original = nameThenGroupHidingAName();
        Known k = Protobuf.parser(Known.class).parseFrom(original);
        assertEquals(original.length, k.getSerializedSize());
        assertArrayEquals(original, k.toByteArray());

        byte[] nested = nestedGroups(3, true);
        Known withNested = Protobuf.parser(Known.class).parseFrom(nested);
        assertArrayEquals(nested, withNested.toByteArray());
    }

    @Test
    void an_unknown_group_is_kept_as_one_group_of_its_number() throws IOException {
        UnknownFieldSet set = Protobuf.parser(Known.class).parseFrom(nameThenGroupHidingAName()).unknownFields();
        assertEquals(List.of(GROUP), List.copyOf(set.asMap().keySet()));
        UnknownFieldSet.Field group = set.get(GROUP);
        assertEquals(1, group.groups().size());
        CodedInputStream content = CodedInputStream.newInstance(group.groups().getFirst());
        assertEquals(WireFormat.makeTag(1, WireFormat.WIRETYPE_LENGTH_DELIMITED), content.readTag());
        assertEquals("admin", content.readString());
        assertTrue(content.isAtEnd());
    }

    @Test
    void deeply_nested_unknown_groups_fail_with_the_limit_not_a_stack_overflow() throws IOException {
        byte[] bytes = nestedGroups(100_000, false);
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Known.class).parseFrom(bytes));
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Plain.class).parseFrom(bytes));
        assertThrows(MalformedProtobufException.class,
                () -> Protobuf.parser(Known.class).parseFrom(new ByteArrayInputStream(bytes)));
        CodedInputStream in = CodedInputStream.newInstance(bytes);
        int tag = in.readTag();
        assertThrows(MalformedProtobufException.class, () -> in.skipField(tag));
    }

    @Test
    void groups_nest_up_to_the_recursion_limit() throws IOException {
        int limit = CodedInputStream.DEFAULT_RECURSION_LIMIT;
        byte[] within = nestedGroups(limit, true);
        assertArrayEquals(within, Protobuf.parser(Known.class).parseFrom(within).toByteArray());

        byte[] past = nestedGroups(limit + 1, true);
        MalformedProtobufException e = assertThrows(MalformedProtobufException.class,
                () -> Protobuf.parser(Known.class).parseFrom(past));
        assertTrue(e.getMessage().contains("too many levels of nesting"), e.getMessage());

        CodedInputStream raised = CodedInputStream.newInstance(past);
        raised.setRecursionLimit(limit + 1);
        assertEquals(limit + 1, nestedGroupCount(Protobuf.parser(Known.class).parseFrom(raised)));
    }

    @Test
    void groups_count_after_the_messages_that_hold_them() throws IOException {
        // A group in a message at depth 1 has one level less to nest.
        int limit = CodedInputStream.DEFAULT_RECURSION_LIMIT;
        assertEquals(limit - 1, nestedGroupCount(Protobuf.parser(Outer.class).parseFrom(inOuter(limit - 1)).inner()));
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Outer.class).parseFrom(inOuter(limit)));
    }

    @Test
    void a_group_still_ends_on_its_own_end_tag() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeTag(GROUP, WireFormat.WIRETYPE_START_GROUP);
        out.writeTag(GROUP + 1, WireFormat.WIRETYPE_START_GROUP);
        out.writeTag(GROUP, WireFormat.WIRETYPE_END_GROUP);
        out.writeTag(GROUP + 1, WireFormat.WIRETYPE_END_GROUP);
        out.flush();
        byte[] crossed = bytes.toByteArray();
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Known.class).parseFrom(crossed));
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Plain.class).parseFrom(crossed));
    }

    @Test
    void a_recorder_that_knows_no_group_drops_it() throws IOException {
        List<Integer> seen = new java.util.ArrayList<>();
        CodedInputStream.UnknownFieldRecorder recorder = new CodedInputStream.UnknownFieldRecorder() {
            @Override public void recordVarint(int fieldNumber, long value) { seen.add(fieldNumber); }
            @Override public void recordFixed64(int fieldNumber, long value) { seen.add(fieldNumber); }
            @Override public void recordLengthDelimited(int fieldNumber, byte[] value) { seen.add(fieldNumber); }
            @Override public void recordFixed32(int fieldNumber, int value) { seen.add(fieldNumber); }
        };
        CodedInputStream in = CodedInputStream.newInstance(nameThenGroupHidingAName());
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            in.skipField(tag, recorder);
        }
        assertEquals(List.of(1), seen, "the field 1 inside the group is not reported as a field of the message");
    }

    @Test
    void a_group_recorded_by_hand_must_be_balanced() throws IOException {
        // A stray END_GROUP in the content would close the group early when written back, and what follows it
        // would read as fields of the message: the same smuggling as before.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeTag(GROUP, WireFormat.WIRETYPE_END_GROUP);
        out.writeString(1, "admin");
        out.writeTag(GROUP, WireFormat.WIRETYPE_START_GROUP);
        out.flush();
        byte[] stray = bytes.toByteArray();
        UnknownFieldSet.Builder builder = UnknownFieldSet.newBuilder();
        assertThrows(IllegalArgumentException.class, () -> builder.recordGroup(GROUP, stray));

        byte[] unclosed = nestedGroups(1, false);
        assertThrows(IllegalArgumentException.class, () -> builder.recordGroup(GROUP, unclosed));
        byte[] truncated = {0x0A, 0x05, 'a'};
        assertThrows(IllegalArgumentException.class, () -> builder.recordGroup(GROUP, truncated));
        byte[] empty = new byte[0];
        assertThrows(IllegalArgumentException.class, () -> builder.recordGroup(0, empty));
        assertTrue(builder.build().isEmpty(), "nothing refused is recorded");
    }

    @Test
    void a_balanced_group_recorded_by_hand_is_written_back() throws IOException {
        byte[] content = nestedGroups(2, true);
        UnknownFieldSet.Builder builder = UnknownFieldSet.newBuilder();
        builder.recordGroup(GROUP, content);
        content[0] = 0; // the caller's array is not the one kept
        Known k = new Known("alice", builder.build());

        Known read = Protobuf.parser(Known.class).parseFrom(k.toByteArray());
        assertEquals("alice", read.name());
        assertArrayEquals(nestedGroups(2, true), read.unknownFields().get(GROUP).groups().getFirst());
    }

    @Test
    void the_groups_handed_out_are_copies() throws IOException {
        byte[] original = nameThenGroupHidingAName();
        Known k = Protobuf.parser(Known.class).parseFrom(original);
        byte[] handedOut = k.unknownFields().get(GROUP).groups().getFirst();
        // Start the content with END_GROUP 99: written back, the group would close early and "admin" would follow.
        handedOut[0] = (byte) 0x9C;
        handedOut[1] = 0x06;
        assertArrayEquals(original, k.toByteArray());
        assertNotSame(handedOut, k.unknownFields().get(GROUP).groups().getFirst());
    }

    /** {@link Outer} whose inner message holds {@code levels} nested groups. */
    private static byte[] inOuter(int levels) throws IOException {
        byte[] inner = nestedGroups(levels, true);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeBytes(1, inner);
        out.flush();
        return bytes.toByteArray();
    }

    /** Groups nested in the single unknown group of {@code k}, that one included. */
    private static int nestedGroupCount(Known k) throws IOException {
        int count = 1;
        CodedInputStream in = CodedInputStream.newInstance(k.unknownFields().get(GROUP).groups().getFirst());
        while (in.readTag() == WireFormat.makeTag(GROUP, WireFormat.WIRETYPE_START_GROUP)) count++;
        return count;
    }
}
