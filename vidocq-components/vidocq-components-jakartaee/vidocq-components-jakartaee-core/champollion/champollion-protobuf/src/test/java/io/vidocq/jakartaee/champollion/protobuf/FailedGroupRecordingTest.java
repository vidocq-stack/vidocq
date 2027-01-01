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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * A group that fails to parse leaves nothing of its content in the decoder: the next unknown group read through the
 * same {@code CodedInputStream} records what it holds, and no more.
 */
class FailedGroupRecordingTest {

    private static final int START_5 = WireFormat.makeTag(5, WireFormat.WIRETYPE_START_GROUP);
    private static final int START_6 = WireFormat.makeTag(6, WireFormat.WIRETYPE_START_GROUP);
    private static final int END_6 = WireFormat.makeTag(6, WireFormat.WIRETYPE_END_GROUP);

    @Test
    void theContentOfAFailedGroupIsNotRecordedWithTheNextOne() throws IOException {
        byte[] bytes = {
                (byte) START_5, 0x08, 0x01, 0x0F,            // a group of field 5: a varint, then a tag of wire type 7
                (byte) START_6, 0x10, 0x02, (byte) END_6};   // a group of field 6: field 2 = 2
        CodedInputStream in = CodedInputStream.newInstance(bytes);
        UnknownFieldSet.Builder failed = UnknownFieldSet.newBuilder();
        assertEquals(START_5, in.readTag());
        assertThrows(MalformedProtobufException.class, () -> in.skipField(START_5, failed));

        UnknownFieldSet.Builder next = UnknownFieldSet.newBuilder();
        assertEquals(START_6, in.readTag());
        assertEquals(true, in.skipField(START_6, next));
        assertArrayEquals(new byte[] {0x10, 0x02}, next.build().get(6).groups().get(0));
    }
}
