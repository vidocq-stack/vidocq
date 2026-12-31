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

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;

import io.vidocq.jakartaee.champollion.protobuf.wkt.Struct;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Value;

import org.junit.jupiter.api.Test;

/**
 * A stream that ends inside an embedded message is truncated, as the same bytes are for a decoder over an array
 * (BUG-20261222-64).
 */
class TruncatedStreamMessageTest {

    /** A {@code Value} holding a {@code Struct} of 20 announced bytes, of which only one entry, empty, arrives. */
    private static final byte[] CUT = {0x2A, 0x14, 0x0A, 0x00};

    @Test
    void anArrayDecoderRefusesIt() {
        assertThrows(MalformedProtobufException.class, () -> Protobuf.parser(Value.class).parseFrom(CUT));
    }

    @Test
    void aStreamDecoderRefusesIt() {
        assertThrows(
                MalformedProtobufException.class,
                () -> Protobuf.parser(Value.class).parseFrom(new ByteArrayInputStream(CUT)));
    }

    /** A length that ends exactly at {@code Integer.MAX_VALUE}, the value that also means "no limit". */
    @Test
    void aStreamDecoderRefusesALengthThatReachesTheEndOfInt() {
        byte[] huge = {0x0A, (byte) 0xF9, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x07};
        assertThrows(
                MalformedProtobufException.class,
                () -> Protobuf.parser(Struct.class).parseFrom(new ByteArrayInputStream(huge)));
    }
}
