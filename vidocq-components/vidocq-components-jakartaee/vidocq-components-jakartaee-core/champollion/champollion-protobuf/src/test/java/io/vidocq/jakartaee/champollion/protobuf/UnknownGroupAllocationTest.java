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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * Skipping an unknown group that is kept costs memory in proportion to the group, not a fixed buffer per group
 * (BUG-20261219-31).
 */
class UnknownGroupAllocationTest {

    private static final int GROUPS = 2_000;
    private static final int GROUP = 15;

    /** {@code GROUPS} empty groups of field 15: two bytes each. */
    private static byte[] emptyGroups() {
        byte[] wire = new byte[GROUPS * 2];
        for (int i = 0; i < GROUPS; i++) {
            wire[2 * i] = (byte) WireFormat.makeTag(GROUP, WireFormat.WIRETYPE_START_GROUP);
            wire[2 * i + 1] = (byte) WireFormat.makeTag(GROUP, WireFormat.WIRETYPE_END_GROUP);
        }
        return wire;
    }

    /** Bytes the current thread allocates while it skips every group; reflection, as the module reads no management module. */
    private static long allocationOfSkipping(CodedInputStream in) throws IOException {
        UnknownFieldSet.Builder unknown = UnknownFieldSet.newBuilder();
        try {
            Object threads = Class.forName("java.lang.management.ManagementFactory")
                    .getMethod("getThreadMXBean").invoke(null);
            Method allocated = Class.forName("com.sun.management.ThreadMXBean")
                    .getMethod("getCurrentThreadAllocatedBytes");
            long before = (Long) allocated.invoke(threads);
            for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
                in.skipField(tag, unknown);
            }
            long used = (Long) allocated.invoke(threads) - before;
            assertEquals(GROUPS, unknown.build().get(GROUP).groups().size());
            return used;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("com.sun.management.ThreadMXBean is not available", e);
        }
    }

    @Test
    void a_group_from_an_array_does_not_allocate_an_encoder_buffer_of_its_own() throws IOException {
        byte[] wire = emptyGroups();
        allocationOfSkipping(CodedInputStream.newInstance(wire)); // warm up
        long perGroup = allocationOfSkipping(CodedInputStream.newInstance(wire)) / GROUPS;
        assertTrue(perGroup < 1024, "allocated " + perGroup + " bytes per two-byte group");
    }

    @Test
    void a_group_from_a_stream_does_not_allocate_an_encoder_buffer_of_its_own() throws IOException {
        byte[] wire = emptyGroups();
        allocationOfSkipping(CodedInputStream.newInstance(new ByteArrayInputStream(wire))); // warm up
        long perGroup =
                allocationOfSkipping(CodedInputStream.newInstance(new ByteArrayInputStream(wire))) / GROUPS;
        assertTrue(perGroup < 1024, "allocated " + perGroup + " bytes per two-byte group");
    }
}
