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
package io.vidocq.jakartaee.champollion.fuzz;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.Arrays;

import io.vidocq.jakartaee.champollion.protobuf.Protobuf;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Any;
import io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Struct;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Value;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * Binary decoding. The first byte of an input chooses the message, the second the size of the reads. Bytes are refused
 * with an {@link IOException}.
 */
class ProtobufDecodeFuzzTest {

    private static final Class<?>[] TYPES = {
        Messages.Everything.class, Struct.class, Value.class, ListValue.class, Any.class
    };

    @FuzzTest(maxDuration = "1m")
    void decode(byte[] input) {
        if (input.length < 2) {
            return;
        }
        var type = TYPES[Math.floorMod(input[0], TYPES.length)];
        var bytes = Arrays.copyOfRange(input, 2, input.length);
        var fromArray = encodedAgain(type, bytes, 0);
        var fromStream = encodedAgain(type, bytes, ChunkedReader.chunkSize(input[1]));
        assertArrayEquals(fromArray, fromStream, "an array and a stream of the same bytes decode differently");
        if (fromArray != null) {
            assertArrayEquals(
                    fromArray, encodedAgain(type, fromArray, 0), "a message written back decodes differently");
        }
    }

    /** The message read from the bytes, serialized; {@code null} if they are refused. */
    private static byte[] encodedAgain(Class<?> type, byte[] bytes, int chunk) {
        var parser = Protobuf.parser(type);
        Object message;
        try {
            message = chunk == 0 ? parser.parseFrom(bytes) : parser.parseFrom(new ChunkedInputStream(bytes, chunk));
        } catch (IOException _) {
            return null;
        }
        var again = Protobuf.toByteArray(message);
        assertEquals(again.length, Protobuf.getSerializedSize(message), "the announced size is not the written one");
        return again;
    }
}
