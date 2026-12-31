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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.StringReader;
import java.lang.reflect.Type;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.UUID;
import java.util.stream.Stream;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.stream.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A value that its type cannot take is refused with a {@link JsonbException}, never with the exception of the class that
 * parses it (BUG-20261222-63).
 */
class RefusedDocumentExceptionTest {

    public enum Colour {
        RED
    }

    static Stream<Arguments> values() {
        return Stream.of(
                Arguments.of("\"2026-12-23T10:00:00+01:00[Europe/ris]\"", ZonedDateTime.class),
                Arguments.of("\"not a date\"", LocalDate.class),
                Arguments.of("\"not an instant\"", Instant.class),
                Arguments.of("\"not a duration\"", Duration.class),
                Arguments.of("\"not a uuid\"", UUID.class),
                Arguments.of("\"BLUE\"", Colour.class));
    }

    @ParameterizedTest
    @MethodSource("values")
    void theRefusalIsAJsonbException(String json, Class<?> type) throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            var fromString = assertThrows(RuntimeException.class, () -> jsonb.fromJson(json, type));
            assertInstanceOf(JsonbException.class, fromString, fromString.toString());
            var reader = new StringReader(json);
            var fromReader = assertThrows(RuntimeException.class, () -> jsonb.fromJson(reader, type));
            assertInstanceOf(JsonbException.class, fromReader, fromReader.toString());
        }
    }

    /** What an application's deserializer throws on purpose reaches the caller as it is. */
    static final class Unprocessable extends RuntimeException {}

    public static final class Order {}

    public static final class Refusing implements JsonbDeserializer<Order> {
        @Override
        public Order deserialize(JsonParser parser, DeserializationContext context, Type type) {
            throw new Unprocessable();
        }
    }

    @Test
    void theExceptionOfAnApplicationDeserializerIsNotWrapped() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(new Refusing()))) {
            assertThrows(Unprocessable.class, () -> jsonb.fromJson("{}", Order.class));
        }
    }
}
