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
package io.vidocq.microprofile.ravel.internal;

import org.eclipse.microprofile.config.spi.Converter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.Year;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A value that cannot be converted may be a secret typed in the wrong key: no message of a failed conversion, nor of
 * its causes, quotes it. The converter names the type it expected; the configuration, which knows the key, adds it.
 */
class ConversionErrorsTest {

    /** What a mistyped secret could look like: it fails every built-in conversion. */
    private static final String SECRET = "s3cr3t-Pa55";

    static Stream<Arguments> everyBuiltInThatCanFail() {
        return Stream.of(
                Arguments.of(Integer.class, SECRET, "int"),
                Arguments.of(Long.class, SECRET, "long"),
                Arguments.of(Float.class, SECRET, "float"),
                Arguments.of(Double.class, SECRET, "double"),
                Arguments.of(Short.class, SECRET, "short"),
                Arguments.of(Byte.class, SECRET, "byte"),
                Arguments.of(Character.class, SECRET, "char"),
                Arguments.of(Class.class, "com.acme." + SECRET, "class"),
                Arguments.of(OptionalInt.class, SECRET, "OptionalInt"),
                Arguments.of(OptionalLong.class, SECRET, "OptionalLong"),
                Arguments.of(OptionalDouble.class, SECRET, "OptionalDouble"),
                Arguments.of(URI.class, SECRET + " with a space", "URI"),
                Arguments.of(URL.class, SECRET, "URL"),
                // an invalid IPv6 literal: refused without asking a DNS
                Arguments.of(InetAddress.class, "[" + SECRET + "]", "InetAddress"),
                Arguments.of(Duration.class, SECRET, "Duration"),
                Arguments.of(Period.class, SECRET, "Period"),
                Arguments.of(LocalDate.class, SECRET, "LocalDate"),
                Arguments.of(LocalTime.class, SECRET, "LocalTime"),
                Arguments.of(LocalDateTime.class, SECRET, "LocalDateTime"),
                Arguments.of(OffsetTime.class, SECRET, "OffsetTime"),
                Arguments.of(OffsetDateTime.class, SECRET, "OffsetDateTime"),
                Arguments.of(ZonedDateTime.class, SECRET, "ZonedDateTime"),
                Arguments.of(Instant.class, SECRET, "Instant"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyBuiltInThatCanFail")
    void aBuiltInConverterNamesTheTypeAndNotTheValue(Class<?> type, String value, String typeName) {
        Converter<?> converter = BuiltInConverters.all().get(type);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> converter.convert(value));

        assertNoValue(failure, SECRET);
        assertTrue(failure.getMessage().contains(typeName), failure.getMessage());
    }

    @Test
    void getValueNamesTheKeyAndTheTypeAndNotTheValue() {
        RavelConfig config = config(Map.of("db.pool.size", SECRET));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> config.getValue("db.pool.size", Integer.class));

        assertEquals("Cannot convert the value of 'db.pool.size' to java.lang.Integer", failure.getMessage());
        assertNoValue(failure, SECRET);
    }

    @Test
    void getOptionalValueNamesTheKeyAndTheTypeAndNotTheValue() {
        RavelConfig config = config(Map.of("db.timeout", SECRET));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> config.getOptionalValue("db.timeout", Duration.class));

        assertEquals("Cannot convert the value of 'db.timeout' to java.time.Duration", failure.getMessage());
        assertNoValue(failure, SECRET);
    }

    @Test
    void anArrayElementNamesTheKeyAndTheArrayTypeAndNotTheValue() {
        RavelConfig config = config(Map.of("ports", "8080," + SECRET));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> config.getValue("ports", int[].class));

        assertEquals("Cannot convert the value of 'ports' to int[]", failure.getMessage());
        assertNoValue(failure, SECRET);
    }

    @Test
    void anEnumNamesTheKeyAndTheTypeAndNotTheValue() {
        RavelConfig config = config(Map.of("level", SECRET));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> config.getValue("level", Level.class));

        assertEquals("Cannot convert the value of 'level' to " + Level.class.getName(), failure.getMessage());
        assertNoValue(failure, SECRET);
    }

    @Test
    void theImplicitEnumConverterNamesTheTypeAndNotTheValue() {
        Converter<Level> converter = ImplicitConverter.create(Level.class);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> converter.convert(SECRET));

        assertEquals("Cannot convert the value to enum " + Level.class.getName(), failure.getMessage());
        assertNoValue(failure, SECRET);
    }

    @Test
    void theImplicitConverterNamesTheTypeAndNotTheValueWhenItWrapsAFailure() {
        // Year.parse(CharSequence) throws a DateTimeParseException, which quotes the text it could not parse
        Converter<Year> converter = ImplicitConverter.create(Year.class);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> converter.convert(SECRET));

        assertEquals("Cannot convert the value to java.time.Year: java.time.format.DateTimeParseException",
                failure.getMessage());
        assertNoValue(failure, SECRET);
    }

    @Test
    void aConverterFailureOtherThanAnIllegalArgumentPassesThroughUnwrapped() {
        IllegalStateException own = new IllegalStateException("the converter's own");
        Converter<Integer> failing = v -> {
            throw own;
        };
        RavelConfig config = new RavelConfig(List.of(MapConfigSource.of("test", 100, Map.of("k", "v"))),
                Map.of(Integer.class, failing), ConversionErrorsTest.class.getClassLoader());

        assertSame(own, assertThrows(IllegalStateException.class, () -> config.getValue("k", Integer.class)));
    }

    public enum Level { LOW, HIGH }

    private static RavelConfig config(Map<String, String> entries) {
        return new RavelConfig(List.of(MapConfigSource.of("test", 100, entries)), BuiltInConverters.all(),
                ConversionErrorsTest.class.getClassLoader());
    }

    /** Neither {@code failure} nor any of its causes quotes {@code value}, in its message or its text. */
    private static void assertNoValue(Throwable failure, String value) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            assertFalse(String.valueOf(current).contains(value), "quotes the value: " + current);
        }
    }
}
