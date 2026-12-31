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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-110: the reader a {@code @JsonbStatic} record gets refuses, with a {@code JsonbException}, a value of
 * the wrong shape where it expects a number, a boolean, a string, an enum constant, an array or an object; it threw the
 * {@code IllegalStateException} of the parser, or the {@code IllegalArgumentException} of {@code Enum.valueOf}, read
 * anything as {@code false} for a boolean, and an object inside a {@code boolean[]} as two elements.
 */
@DisplayName("JSON-B codegen — generated readers refuse a value of the wrong shape (BUG-20261210-110)")
class StaticBindingMalformedInputTest {

    @TempDir
    static Path tmp;

    private static GeneratedBindings bindings;
    private static jakarta.json.bind.Jsonb jsonb;
    private static Class<?> rec;

    @BeforeAll
    static void compile() throws Exception {
        bindings = GeneratedBindings.compile(tmp, Map.of("shape.Rec", """
                package shape;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Rec(int n, int[] xs, java.util.List<Integer> li, java.util.Optional<Integer> oi,
                                  java.util.Map<String, Integer> m, long[] ls, double[] ds, boolean b,
                                  boolean[] bs, String s, Color c, java.util.Optional<String> os, String[] ss,
                                  Inner inner, java.util.List<Color> lc, java.util.Map<String, Color> mc) {}
                """, "shape.Inner", """
                package shape;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Inner(String s) {}
                """, "shape.Color", """
                package shape;
                public enum Color { RED }
                """));
        jsonb = bindings.jsonbWithBindings();
        rec = bindings.type("shape.Rec");
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
        bindings.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"n\":\"x\"}", "{\"n\":{}}", "{\"xs\":[\"x\"]}", "{\"xs\":[null]}", "{\"xs\":\"x\"}",
            "{\"li\":[\"x\"]}", "{\"li\":{}}", "{\"oi\":\"x\"}", "{\"m\":{\"a\":\"x\"}}", "{\"m\":[1]}",
            "{\"ls\":[null]}", "{\"ds\":[true]}", "{\"b\":\"x\"}", "{\"b\":1}", "{\"bs\":[\"x\"]}", "{\"bs\":[null]}",
            "{\"bs\":[{}]}", "{\"oi\":true}", "\"x\"", "[]", "{\"s\":{}}", "{\"s\":[]}", "{\"s\":true}",
            "{\"c\":\"NOPE\"}", "{\"c\":{}}", "{\"c\":1}", "{\"os\":{}}", "{\"ss\":[{}]}", "{\"inner\":{\"s\":{}}}",
            "{\"lc\":[\"NOPE\"]}", "{\"mc\":{\"a\":\"NOPE\"}}"})
    void aValueOfTheWrongShapeIsRefused(String json) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, rec));
    }

    @Test
    void anUnknownEnumConstantIsNamedInTheRefusal() {
        var e = assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"c\":\"NOPE\"}", rec));
        assertTrue(e.getMessage().contains("NOPE") && e.getMessage().contains("shape.Color"), e.getMessage());
    }

    @Test
    void aWellFormedDocumentIsStillRead() throws Exception {
        assertTrue(bindings.hasBinding("shape.Rec"));
        Object value = jsonb.fromJson("{\"n\":1,\"xs\":[1,2],\"li\":[3,null],\"oi\":4,\"m\":{\"a\":5},\"ls\":[6],"
                + "\"ds\":[1.5],\"b\":true,\"bs\":[true,false],\"s\":\"t\",\"c\":\"RED\",\"os\":\"u\",\"ss\":[\"v\",null],"
                + "\"inner\":{\"s\":\"w\"},\"lc\":[\"RED\"],\"mc\":{\"a\":\"RED\"}}", rec);
        assertEquals(1, rec.getMethod("n").invoke(value));
        assertEquals(java.util.Arrays.asList(3, null), rec.getMethod("li").invoke(value));
        assertEquals(true, rec.getMethod("b").invoke(value));
        assertEquals(2, ((boolean[]) rec.getMethod("bs").invoke(value)).length);
        assertEquals("t", rec.getMethod("s").invoke(value));
        assertEquals("RED", String.valueOf(rec.getMethod("c").invoke(value)));
        assertEquals(java.util.Optional.of("u"), rec.getMethod("os").invoke(value));
        assertEquals(java.util.Arrays.asList("v", null), java.util.Arrays.asList((String[]) rec.getMethod("ss").invoke(value)));
        assertEquals("[RED]", String.valueOf(rec.getMethod("lc").invoke(value)));
    }
}
