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

import java.util.List;
import java.util.Map;

import io.vidocq.jakartaee.champollion.protobuf.FieldType;
import io.vidocq.jakartaee.champollion.protobuf.Message;
import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;

/** The message the Protobuf target decodes: every shape of a field, one of them its own type. */
public final class Messages {

    private Messages() {}

    public enum Kind {
        NONE,
        SOME
    }

    // A bytes field is a byte[] in the binding under test; the record is never compared.
    @SuppressWarnings("ArrayRecordComponent")
    @ProtobufMessage
    public record Everything(
            @ProtobufField(number = 1, type = FieldType.INT32) int int32,
            @ProtobufField(number = 2, type = FieldType.INT64) long int64,
            @ProtobufField(number = 3, type = FieldType.UINT32) int uint32,
            @ProtobufField(number = 4, type = FieldType.UINT64) long uint64,
            @ProtobufField(number = 5, type = FieldType.SINT32) int sint32,
            @ProtobufField(number = 6, type = FieldType.SINT64) long sint64,
            @ProtobufField(number = 7, type = FieldType.BOOL) boolean bool,
            @ProtobufField(number = 8, type = FieldType.ENUM) Kind kind,
            @ProtobufField(number = 9, type = FieldType.FIXED32) int fixed32,
            @ProtobufField(number = 10, type = FieldType.SFIXED64) long sfixed64,
            @ProtobufField(number = 11, type = FieldType.FLOAT) float flt,
            @ProtobufField(number = 12, type = FieldType.DOUBLE) double dbl,
            @ProtobufField(number = 13, type = FieldType.STRING) String str,
            @ProtobufField(number = 14, type = FieldType.BYTES) byte[] bytes,
            @ProtobufField(number = 15, type = FieldType.MESSAGE) Everything nested,
            @ProtobufField(number = 16, type = FieldType.INT32) List<Integer> packed,
            @ProtobufField(number = 17, type = FieldType.DOUBLE, packed = false) List<Double> expanded,
            @ProtobufField(number = 18, type = FieldType.STRING) List<String> strings,
            @ProtobufField(number = 19, type = FieldType.MESSAGE) List<Everything> messages,
            @ProtobufField(number = 20, type = FieldType.MAP, mapKey = FieldType.STRING, mapValue = FieldType.MESSAGE)
                    Map<String, Everything> byName,
            @ProtobufField(number = 21, type = FieldType.MAP, mapKey = FieldType.SINT64, mapValue = FieldType.ENUM)
                    Map<Long, Kind> byNumber,
            @ProtobufField(number = 22, type = FieldType.STRING, explicitPresence = true, oneofGroup = "one")
                    String name,
            @ProtobufField(number = 23, type = FieldType.INT32, explicitPresence = true, oneofGroup = "one")
                    Integer id)
            implements Message {}
}
