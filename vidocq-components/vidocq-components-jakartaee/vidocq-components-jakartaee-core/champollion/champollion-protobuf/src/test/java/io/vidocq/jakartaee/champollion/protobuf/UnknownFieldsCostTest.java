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
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * The unknown fields a message keeps cost their bytes, a small multiple of them: each distinct field number used to
 * cost a map entry, a builder with five lists and their arrays (about 300 bytes for 4 bytes on the wire), and the set
 * was copied again when it was built.
 */
class UnknownFieldsCostTest {

    private static final int FIELDS = 20_000;

    /** {@code FIELDS} varint fields, each with its own number. */
    private static byte[] distinctFields() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        for (int i = 0; i < FIELDS; i++) out.writeUInt64(1_000 + i, 1);
        out.flush();
        return bytes.toByteArray();
    }

    private static UnknownFieldSet read(byte[] wire) throws IOException {
        CodedInputStream in = CodedInputStream.newInstance(wire);
        UnknownFieldSet.Builder unknown = UnknownFieldSet.newBuilder();
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) in.skipField(tag, unknown);
        return unknown.build();
    }

    private static long allocatedBy(Runnable call) {
        try {
            Object threads = Class.forName("java.lang.management.ManagementFactory")
                    .getMethod("getThreadMXBean").invoke(null);
            Method allocated = Class.forName("com.sun.management.ThreadMXBean")
                    .getMethod("getCurrentThreadAllocatedBytes");
            call.run();
            long before = (Long) allocated.invoke(threads);
            call.run();
            return (Long) allocated.invoke(threads) - before;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("com.sun.management.ThreadMXBean is not available", e);
        }
    }

    @Test
    void distinctUnknownFieldsCostAFewTimesTheirBytes() throws IOException {
        byte[] wire = distinctFields();
        long bytes = allocatedBy(() -> {
            try {
                read(wire);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        // 20,000 fields of 4 bytes: what was kept, one small entry per field, and the list that holds them.
        assertTrue(bytes < 100L * FIELDS, bytes + " bytes allocated for " + wire.length + " bytes of fields");
    }

    @Test
    void theViewPerFieldNumberIsTheSameAsBefore() throws IOException {
        byte[] wire = distinctFields();
        UnknownFieldSet set = read(wire);
        assertEquals(FIELDS, set.asMap().size());
        assertEquals(java.util.List.of(1L), set.get(1_000 + 7).varints());
        assertEquals(set, read(wire));
        assertEquals(set.hashCode(), read(wire).hashCode());
        ByteArrayOutputStream rewritten = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(rewritten);
        set.writeTo(out);
        out.flush();
        assertArrayEquals(wire, rewritten.toByteArray());
        assertEquals(wire.length, set.getSerializedSize());
    }
}
