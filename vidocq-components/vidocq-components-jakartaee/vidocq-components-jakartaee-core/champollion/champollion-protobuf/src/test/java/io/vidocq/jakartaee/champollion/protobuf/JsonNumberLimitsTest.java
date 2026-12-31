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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-20261203-18: the proto3 JSON mapping bounds the numbers it converts, from a JSON number or from a string. */
class JsonNumberLimitsTest {

    @ProtobufMessage
    public record Integers(
            @ProtobufField(number = 1, type = FieldType.INT32) int int32,
            @ProtobufField(number = 2, type = FieldType.UINT32) int uint32,
            @ProtobufField(number = 3, type = FieldType.INT64) long int64,
            @ProtobufField(number = 4, type = FieldType.UINT64) long uint64
    ) implements Message {}

    private static void rejected(String json, String reason) {
        RuntimeException e = assertThrows(RuntimeException.class, () -> ProtobufJson.fromJson(Integers.class, json));
        assertTrue(String.valueOf(e.getMessage()).contains(reason), () -> String.valueOf(e.getMessage()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"int32", "uint32", "int64", "uint64"})
    void aHugeNegativeExponentIsRejectedBeforeTheConversion(String field) {
        rejected("{\"" + field + "\":1e-10000000}", "scale");
        rejected("{\"" + field + "\":\"1e-10000000\"}", "scale");
        rejected("{\"" + field + "\":\"0e-10000000\"}", "scale");
        // The scale for which "precision - scale" no longer fits an int.
        rejected("{\"" + field + "\":\"1e2147483647\"}", "scale");
    }

    @ParameterizedTest
    @ValueSource(strings = {"int32", "uint32", "int64", "uint64"})
    void theDefaultScaleLimitIsOneThousand(String field) {
        rejected("{\"" + field + "\":1e-1001}", "scale");
        rejected("{\"" + field + "\":\"0e1001\"}", "scale");
    }

    @ParameterizedTest
    @ValueSource(strings = {"int32", "uint32", "int64", "uint64"})
    void aLongStringIsRejectedBeforeTheConversion(String field) {
        rejected("{\"" + field + "\":\"1." + "0".repeat(1000) + "\"}", "longer than 1000");
    }
}
