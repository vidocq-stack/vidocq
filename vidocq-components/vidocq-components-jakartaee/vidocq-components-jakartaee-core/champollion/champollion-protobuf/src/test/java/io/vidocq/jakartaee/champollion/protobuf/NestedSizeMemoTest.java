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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Serialising a message measures each nested message once, not once at every level above it: the cost grows with the
 * size of the message, not with its depth times its size (BUG-20261219-33). The count is the number of times the
 * accessor of a field that holds a text is read.
 */
class NestedSizeMemoTest {

    private static final int DEPTH = 40;
    private static final AtomicInteger LEAF_READS = new AtomicInteger();

    @ProtobufMessage
    public record Node(
            @ProtobufField(number = 1, type = FieldType.MESSAGE) Node child,
            @ProtobufField(number = 2, type = FieldType.STRING) String leaf,
            @ProtobufField(number = 3, type = FieldType.MESSAGE) List<Node> more
    ) {
        @Override
        public String leaf() {
            if (leaf != null) LEAF_READS.incrementAndGet();
            return leaf;
        }
    }

    @BeforeEach
    void reset() {
        LEAF_READS.set(0);
    }

    private static Node chain(int depth) {
        Node node = new Node(null, "payload", null);
        for (int i = 1; i < depth; i++) node = new Node(node, null, null);
        return node;
    }

    /** The innermost message once as the child and once in a list: a message in two places is sized in each. */
    private static Node chainWithList(int depth) {
        Node node = new Node(null, "payload", null);
        for (int i = 1; i < depth; i++) node = new Node(node, null, List.of(new Node(null, "x", null)));
        return node;
    }

    @Test
    void the_size_of_a_chain_is_measured_once() {
        Node root = chain(DEPTH);
        int size = Protobuf.getSerializedSize(root);
        assertTrue(size > DEPTH);
        assertEquals(1, LEAF_READS.get());
    }

    @Test
    void a_chain_is_measured_once_and_written_once_to_an_array() {
        Node root = chain(DEPTH);
        byte[] bytes = Protobuf.toByteArray(root);
        assertEquals(2, LEAF_READS.get());
        assertEquals(Protobuf.getSerializedSize(root), bytes.length);
    }

    @Test
    void a_chain_is_measured_once_and_written_once_to_a_stream() throws IOException {
        Node root = chain(DEPTH);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Protobuf.writeTo(root, out);
        assertEquals(2, LEAF_READS.get());
        LEAF_READS.set(0);
        assertArrayEquals(Protobuf.toByteArray(root), out.toByteArray());
    }

    @Test
    void messages_in_lists_are_measured_once_each() {
        Node root = chainWithList(DEPTH);
        Protobuf.toByteArray(root);
        // The innermost leaf, and the leaf of each list item: DEPTH - 1 of them, each read to measure and to write.
        assertEquals(2 * DEPTH, LEAF_READS.get());
    }

    @Test
    void the_bytes_do_not_change() throws IOException {
        Node root = chainWithList(5);
        byte[] viaArray = Protobuf.toByteArray(root);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Protobuf.writeTo(root, out);
        assertArrayEquals(viaArray, out.toByteArray());
        Node back = Protobuf.parser(Node.class).parseFrom(viaArray);
        assertArrayEquals(viaArray, Protobuf.toByteArray(back));
    }
}
