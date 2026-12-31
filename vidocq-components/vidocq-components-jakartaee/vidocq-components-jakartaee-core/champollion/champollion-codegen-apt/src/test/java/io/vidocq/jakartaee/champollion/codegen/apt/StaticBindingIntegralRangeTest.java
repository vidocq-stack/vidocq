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
package io.vidocq.jakartaee.champollion.codegen.apt;

import jakarta.json.bind.JsonbException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261223-70: the reader a {@code @JsonbStatic} record gets refuses, with a {@code JsonbException}, a number its
 * integral component cannot hold, or a number with a fraction; it kept the low-order bits ({@code 4294969096} read as
 * {@code 1800} into an {@code int}) or dropped the fraction.
 */
@DisplayName("JSON-B codegen — generated readers refuse a number out of an integral type's range (BUG-20261223-70)")
class StaticBindingIntegralRangeTest {

    @TempDir
    static Path tmp;

    private static GeneratedBindings bindings;
    private static jakarta.json.bind.Jsonb jsonb;
    private static Class<?> rec;

    @BeforeAll
    static void compile() throws Exception {
        bindings = GeneratedBindings.compile(tmp, Map.of("range.Rec", """
                package range;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Rec(int i, long l, short s, byte b, int[] is, long[] ls,
                                  java.util.List<Integer> li, java.util.List<Long> ll, java.util.List<Short> lsh,
                                  java.util.List<Byte> lb, java.util.Optional<Integer> oi,
                                  java.util.Map<String, Integer> mi, Inner inner) {}
                """, "range.Inner", """
                package range;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Inner(int weightGrams) {}
                """));
        jsonb = bindings.jsonbWithBindings();
        rec = bindings.type("range.Rec");
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
        bindings.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"i\":4294969096}", "{\"i\":2147483648}", "{\"i\":-2147483649}", "{\"i\":18446744073709553416}",
            "{\"i\":1.5}", "{\"i\":1e10}", "{\"i\":1e-1}", "{\"i\":1e99999}",
            "{\"l\":9223372036854775808}", "{\"l\":-9223372036854775809}", "{\"l\":18446744073709553416}",
            "{\"l\":0.5}",
            "{\"s\":32768}", "{\"s\":-32769}", "{\"s\":65541}", "{\"s\":2.5}",
            "{\"b\":128}", "{\"b\":-129}", "{\"b\":257}", "{\"b\":0.1}",
            "{\"is\":[1,4294969096]}", "{\"is\":[1.5]}", "{\"ls\":[18446744073709553416]}",
            "{\"li\":[4294969096]}", "{\"ll\":[9223372036854775808]}", "{\"lsh\":[32768]}", "{\"lb\":[128]}",
            "{\"oi\":4294969096}", "{\"mi\":{\"a\":4294969096}}", "{\"inner\":{\"weightGrams\":4294969096}}"})
    void aNumberOutOfTheRangeOfItsTypeIsRefused(String json) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, rec));
    }

    @Test
    void theRefusalNamesTheType() {
        var e = assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"i\":4294969096}", rec));
        assertTrue(e.getMessage().contains("int"), e.getMessage());
    }

    @Test
    void theBoundsAndIntegralNumbersWrittenWithAFractionOrAnExponentAreStillRead() throws Exception {
        assertTrue(bindings.hasBinding("range.Rec"));
        Object value = jsonb.fromJson("{\"i\":2147483647,\"l\":-9223372036854775808,\"s\":-32768,\"b\":127,"
                + "\"is\":[-2147483648,1.0,1e2],\"ls\":[9223372036854775807],\"li\":[3],\"ll\":[4],\"lsh\":[5],"
                + "\"lb\":[-128],\"oi\":7,\"mi\":{\"a\":8},\"inner\":{\"weightGrams\":1800}}", rec);
        assertEquals(Integer.MAX_VALUE, rec.getMethod("i").invoke(value));
        assertEquals(Long.MIN_VALUE, rec.getMethod("l").invoke(value));
        assertEquals(Short.MIN_VALUE, rec.getMethod("s").invoke(value));
        assertEquals(Byte.MAX_VALUE, rec.getMethod("b").invoke(value));
        assertArrayEquals(new int[]{Integer.MIN_VALUE, 1, 100}, (int[]) rec.getMethod("is").invoke(value));
        assertArrayEquals(new long[]{Long.MAX_VALUE}, (long[]) rec.getMethod("ls").invoke(value));
        assertEquals(List.of((short) 5), rec.getMethod("lsh").invoke(value));
        assertEquals(List.of((byte) -128), rec.getMethod("lb").invoke(value));
        assertEquals(Optional.of(7), rec.getMethod("oi").invoke(value));
        assertEquals(Map.of("a", 8), rec.getMethod("mi").invoke(value));
        assertEquals("Inner[weightGrams=1800]", String.valueOf(rec.getMethod("inner").invoke(value)));
    }
}
