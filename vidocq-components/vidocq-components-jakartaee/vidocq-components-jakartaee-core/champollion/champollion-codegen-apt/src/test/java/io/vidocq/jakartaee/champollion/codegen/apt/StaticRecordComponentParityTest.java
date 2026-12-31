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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The binding generated for a {@code @JsonbStatic} record writes what the reflective runtime writes for the same
 * record, whatever JSON-B annotation its components carry and wherever the runtime finds it: on the component, its
 * accessor or its field, on the record type or on its package (BUG-20261215-11). The runtime side is the same
 * sources compiled without the processor, so no generated binding can serve it.
 */
class StaticRecordComponentParityTest {

    private static final String STATIC = "@io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic\n";
    private static final String IMPORTS = "import jakarta.json.bind.annotation.*;\n";
    private static final String PAR = "package par;\n" + IMPORTS + STATIC;
    private static final String NILLABLE_PACKAGE = "nil";
    private static final String NAN_OR_INFINITY = "JSON does not allow NaN or Infinity";

    private static final Map<String, String> SOURCES = Map.ofEntries(
            Map.entry("par.Renamed", PAR + "public record Renamed(@JsonbProperty(\"full_name\") String name) {}"),
            Map.entry("par.Hidden", PAR + "public record Hidden(String login, @JsonbTransient String token) {}"),
            Map.entry("par.Noted", PAR + "public record Noted(String title, @JsonbNillable String note) {}"),
            Map.entry("par.PropertyNillable",
                    PAR + "public record PropertyNillable(@JsonbProperty(nillable = true) String note) {}"),
            Map.entry("par.AccessorPropertyNillable", PAR + """
                    public record AccessorPropertyNillable(String note) {
                        @JsonbProperty(nillable = true) @Override public String note() { return note; }
                    }
                    """),
            Map.entry("par.PropertyNillableList", PAR + "public record PropertyNillableList("
                    + "@JsonbProperty(nillable = true) java.util.List<String> tags) {}"),
            Map.entry("par.NotNillable", PAR + "public record NotNillable(@JsonbNillable(false) String note) {}"),
            Map.entry("par.TypeNillable", PAR + "@JsonbNillable public record TypeNillable(String note, int count) {}"),
            Map.entry("par.TypeNillableOverridden",
                    PAR + "@JsonbNillable public record TypeNillableOverridden(@JsonbNillable(false) String note) {}"),
            Map.entry("par.NillableOptional",
                    PAR + "public record NillableOptional(@JsonbNillable java.util.Optional<String> note) {}"),
            Map.entry("par.Ordered", PAR + """
                    @JsonbPropertyOrder({"c", "renamed", "unknown"})
                    public record Ordered(String a, @JsonbProperty("renamed") String b, String c, String d) {}
                    """),
            Map.entry("par.OrderedTransient", PAR + """
                    @JsonbPropertyOrder({"b", "a"})
                    public record OrderedTransient(String a, @JsonbTransient String hidden, String b) {}
                    """),
            Map.entry("par.OrderedByJavaName", PAR + """
                    @JsonbPropertyOrder({"b", "a"})
                    public record OrderedByJavaName(String a, @JsonbProperty("bb") String b) {}
                    """),
            Map.entry("par.OrderedNameClash", PAR + """
                    @JsonbPropertyOrder({"b", "a"})
                    public record OrderedNameClash(String a, @JsonbProperty("a2") String b,
                                                   @JsonbProperty("b") String c) {}
                    """),
            Map.entry("par.Floats", PAR + "public record Floats(float f, java.util.List<Float> l, "
                    + "java.util.Optional<Float> o, java.util.Map<String, Float> m) {}"),
            Map.entry("par.Primitives", PAR + "public record Primitives(int i, long l, short s, byte b, boolean z, "
                    + "float f, double d, @JsonbProperty(\"renamed\") int r) {}"),
            Map.entry(NILLABLE_PACKAGE + ".package-info",
                    "@jakarta.json.bind.annotation.JsonbNillable\npackage " + NILLABLE_PACKAGE + ";"),
            Map.entry(NILLABLE_PACKAGE + ".PackageNillable", "package " + NILLABLE_PACKAGE + ";\n" + IMPORTS + STATIC
                    + "public record PackageNillable(String note, java.util.Map<String, Integer> counts) {}"));

    private static GeneratedBindings generated;
    private static GeneratedBindings reflective;

    @BeforeAll
    static void compile(@TempDir Path withProcessor, @TempDir Path withoutProcessor) throws Exception {
        generated = GeneratedBindings.compile(withProcessor, SOURCES);
        reflective = GeneratedBindings.compile(withoutProcessor, SOURCES, List.of("-proc:none"), null);
    }

    @AfterAll
    static void close() throws Exception {
        generated.close();
        reflective.close();
    }

    /** {@code type}, built from {@code args}, is written as {@code json} by its binding and by the runtime. */
    private static void assertBothWrite(String type, String json, Object... args) throws Exception {
        assertTrue(generated.hasBinding(type), generated.notes()::toString);
        assertFalse(reflective.hasBinding(type), type);
        assertEquals(json, reflective.writeRuntime(type, reflective.newInstance(type, args)), type + " runtime");
        assertEquals(json, generated.writeStatic(type, generated.newInstance(type, args)), type + " binding");
    }

    /** {@code type} is read from {@code json} into the same value by its binding and by the runtime. */
    private static void assertBothRead(String type, String json) throws Exception {
        assertEquals(reflective.readRuntime(type, json).toString(), generated.readStatic(type, json).toString(),
                type + " read");
    }

    @Test
    void aRenamedComponent() throws Exception {
        assertBothWrite("par.Renamed", "{\"full_name\":\"n\"}", "n");
        assertBothRead("par.Renamed", "{\"full_name\":\"n\",\"name\":\"x\"}");
    }

    @Test
    void aTransientComponent() throws Exception {
        assertBothWrite("par.Hidden", "{\"login\":\"a\"}", "a", "secret");
        assertBothRead("par.Hidden", "{\"login\":\"a\",\"token\":\"x\"}");
    }

    @Test
    void aNillableComponent() throws Exception {
        assertBothWrite("par.Noted", "{\"title\":\"t\",\"note\":null}", "t", null);
    }

    @Test
    void aPropertyMarkedNillableOnTheComponent() throws Exception {
        assertBothWrite("par.PropertyNillable", "{\"note\":null}", (Object) null);
        assertBothRead("par.PropertyNillable", "{\"note\":null}");
    }

    @Test
    void aPropertyMarkedNillableOnTheAccessor() throws Exception {
        assertBothWrite("par.AccessorPropertyNillable", "{\"note\":null}", (Object) null);
    }

    @Test
    void aPropertyMarkedNillableOfAContainer() throws Exception {
        assertBothWrite("par.PropertyNillableList", "{\"tags\":null}", (Object) null);
    }

    @Test
    void aComponentMarkedNotNillable() throws Exception {
        assertBothWrite("par.NotNillable", "{}", (Object) null);
    }

    @Test
    void aRecordMarkedNillable() throws Exception {
        assertBothWrite("par.TypeNillable", "{\"note\":null,\"count\":0}", null, 0);
    }

    @Test
    void aComponentNotNillableInARecordMarkedNillable() throws Exception {
        assertBothWrite("par.TypeNillableOverridden", "{}", (Object) null);
    }

    @Test
    void aNillableOptionalEmptyOrNull() throws Exception {
        assertBothWrite("par.NillableOptional", "{\"note\":null}", Optional.empty());
        assertBothWrite("par.NillableOptional", "{\"note\":null}", (Object) null);
        assertBothWrite("par.NillableOptional", "{\"note\":\"n\"}", Optional.of("n"));
    }

    /** The names {@code @JsonbPropertyOrder} lists first, in its order, then the others as declared. */
    @Test
    void aRecordWithAPropertyOrder() throws Exception {
        assertBothWrite("par.Ordered", "{\"c\":\"3\",\"renamed\":\"2\",\"a\":\"1\",\"d\":\"4\"}", "1", "2", "3", "4");
        assertBothRead("par.Ordered", "{\"d\":\"4\",\"renamed\":\"2\",\"a\":\"1\",\"c\":\"3\"}");
    }

    @Test
    void aRecordWithAPropertyOrderAndATransientComponent() throws Exception {
        assertBothWrite("par.OrderedTransient", "{\"b\":\"2\",\"a\":\"1\"}", "1", "secret", "2");
    }

    @Test
    void aPackageMarkedNillable() throws Exception {
        assertBothWrite("nil.PackageNillable", "{\"note\":null,\"counts\":null}", null, null);
    }

    /** {@code @JsonbPropertyOrder} names a component by its Java name too, as the JSON-B API says. */
    @Test
    void aPropertyOrderByJavaName() throws Exception {
        assertBothWrite("par.OrderedByJavaName", "{\"bb\":\"2\",\"a\":\"1\"}", "1", "2");
    }

    /** A JSON name wins over the Java name of another component, as on a class. */
    @Test
    void aPropertyOrderWhereAJavaNameIsTheJsonNameOfAnother() throws Exception {
        assertBothWrite("par.OrderedNameClash", "{\"b\":\"3\",\"a\":\"1\",\"a2\":\"2\"}", "1", "2", "3");
    }

    /**
     * A {@code float} is written as the decimal value {@code Float.toString} gives, as a {@code BigDecimal}, never
     * widened to {@code double}.
     */
    @Test
    void aFloatEverywhereItAppears() throws Exception {
        String json = "{\"f\":0.1,\"l\":[0.1,null],\"o\":0.1,\"m\":{\"k\":0.1}}";
        List<Float> list = new java.util.ArrayList<>(List.of(0.1f));
        list.add(null);
        assertBothWrite("par.Floats", json, 0.1f, list, Optional.of(0.1f), Map.of("k", 0.1f));
        assertBothRead("par.Floats", json);
        assertEquals(generated.newInstance("par.Floats", 0.1f, list, Optional.of(0.1f), Map.of("k", 0.1f)).toString(),
                generated.readStatic("par.Floats", json).toString());
    }

    /** Large, small and signed values come out as the runtime writes them, and read back. */
    @Test
    void floatsOfEveryMagnitude() throws Exception {
        for (float f : new float[] {1.0E10f, -0.0f, -2.5f, Float.MIN_VALUE, Float.MAX_VALUE, 1.0E-5f, 123456.79f}) {
            Object value = generated.newInstance("par.Floats", f, List.of(f), Optional.of(f), Map.of("k", f));
            String binding = generated.writeStatic("par.Floats", value);
            assertEquals(reflective.writeRuntime("par.Floats",
                    reflective.newInstance("par.Floats", f, List.of(f), Optional.of(f), Map.of("k", f))), binding,
                    () -> "float " + f);
            assertEquals(reflective.readRuntime("par.Floats", binding).toString(),
                    generated.readStatic("par.Floats", binding).toString(), () -> "float " + f);
        }
    }

    /** A float that JSON cannot hold is refused by both, as the generator refuses a double one. */
    @Test
    void aFloatThatJsonCannotHold() throws Exception {
        for (float f : new float[] {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            Object runtimeValue = reflective.newInstance("par.Floats", f, List.of(), Optional.empty(), Map.of());
            Object bindingValue = generated.newInstance("par.Floats", f, List.of(), Optional.empty(), Map.of());
            var runtime = assertThrows(RuntimeException.class,
                    () -> reflective.writeRuntime("par.Floats", runtimeValue));
            try (var jsonb = generated.jsonbWithBindings()) {
                var binding = assertThrows(RuntimeException.class, () -> jsonb.toJson(bindingValue));
                assertEquals(runtime.getClass(), binding.getClass(), () -> "float " + f);
                assertEquals(runtime.getMessage(), binding.getMessage(), () -> "float " + f);
            }
            var direct = assertThrows(NumberFormatException.class,
                    () -> generated.writeStatic("par.Floats", bindingValue));
            assertEquals(NAN_OR_INFINITY, direct.getMessage());
            assertTrue(runtime.getMessage().contains(NAN_OR_INFINITY), runtime::getMessage);
        }
    }

    /** A JSON null for a primitive component is refused by both, naming the property; absent, it reads 0. */
    @Test
    void aNullForAPrimitiveComponent() throws Exception {
        for (String property : List.of("i", "l", "s", "b", "z", "f", "d", "renamed")) {
            String json = "{\"" + property + "\":null}";
            var runtime = assertThrows(JsonbException.class, () -> reflective.readRuntime("par.Primitives", json));
            var binding = assertThrows(JsonbException.class, () -> generated.readStatic("par.Primitives", json));
            assertEquals(runtime.getMessage(), binding.getMessage(), json);
            assertTrue(binding.getMessage().endsWith(" " + property), binding::getMessage);
        }
        assertBothRead("par.Primitives", "{}");
        assertBothRead("par.Primitives", "{\"i\":1,\"z\":true,\"f\":0.5,\"renamed\":2}");
    }
}
