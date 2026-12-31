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
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.vidocq.jakartaee.champollion.protobuf.wkt.Any;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Timestamp;
import io.vidocq.jakartaee.champollion.protobuf.wkt.Value;

import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;

/**
 * {@code ProtobufJson.fromJson} reads one JSON document, and refuses a malformed {@code Any} with an
 * {@code IOException} (BUG-20261209-126).
 */
class JsonDocumentShapeTest {

    @ProtobufMessage
    public record Point(@ProtobufField(number = 1, type = FieldType.INT32) int x) {}

    @ProtobufMessage
    public record Holder(@ProtobufField(number = 1, type = FieldType.MESSAGE) Any any) {}

    @Test
    void content_after_the_document_is_refused() {
        assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Point.class, "{\"x\":1} x"));
        assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Point.class, "{\"x\":1} {\"x\":2}"));
        assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Point.class, "{\"x\":1}]"));
        assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Value.class, "1 2"));
        assertThrows(UncheckedIOException.class,
                () -> ProtobufJson.fromJson(Timestamp.class, "\"1970-01-01T00:00:00Z\" \"x\""));
        assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Any.class, "{} {}"));
    }

    @Test
    void white_space_after_the_document_is_accepted() {
        assertEquals(new Point(1), ProtobufJson.fromJson(Point.class, " {\"x\":1} \n\t "));
        assertEquals(Value.ofNumber(2), ProtobufJson.fromJson(Value.class, "2 "));
    }

    @Test
    void an_at_type_that_is_no_string_is_refused_with_an_io_exception() {
        for (String type : new String[] {"5", "null", "true", "{}", "[\"a/b\"]"}) {
            String any = "{\"@type\":" + type + "}";
            assertThrows(UncheckedIOException.class, () -> ProtobufJson.fromJson(Any.class, any), any);
            assertThrows(UncheckedIOException.class,
                    () -> ProtobufJson.fromJson(Holder.class, "{\"any\":" + any + "}"), any);
        }
    }
}
