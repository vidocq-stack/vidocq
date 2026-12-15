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
package io.vidocq.champollion.codegen.apt;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The binding generated for a {@code @JsonbStatic} record writes what the reflective runtime writes for the same
 * record, whatever JSON-B annotation its components carry and wherever the runtime finds it: on the component, its
 * accessor or its field, on the record type or on its package (BUG-20261215-11). The runtime side is the same
 * sources compiled without the processor, so no generated binding can serve it.
 */
class StaticRecordComponentParityTest {

    private static final String STATIC = "@io.vidocq.champollion.jsonb.spi.JsonbStatic\n";
    private static final String IMPORTS = "import jakarta.json.bind.annotation.*;\n";
    private static final String PAR = "package par;\n" + IMPORTS + STATIC;
    private static final String NILLABLE_PACKAGE = "nil";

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
}
