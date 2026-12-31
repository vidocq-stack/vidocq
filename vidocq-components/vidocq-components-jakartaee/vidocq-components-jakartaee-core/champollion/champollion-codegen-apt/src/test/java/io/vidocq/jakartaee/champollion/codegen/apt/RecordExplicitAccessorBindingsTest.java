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

import jakarta.json.bind.Jsonb;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A JSON-B annotation on a record component lands on the private field and on the accessor the compiler writes
 * (JLS 8.10.3); a record that declares its accessor itself keeps it on the field only. The bindings generated for a
 * {@code @JsonbStatic} record and for a record a JAX-RS resource exchanges keep the component's customisation, as
 * the runtime does (BUG-20261212-34).
 */
class RecordExplicitAccessorBindingsTest {

    private static final Map<String, String> SOURCES = Map.ofEntries(
            Map.entry("acc.Resource", """
                    package acc;
                    import jakarta.ws.rs.*;
                    @Path("/acc")
                    public class Resource {
                        @GET @Path("a") public Account account() { return null; }
                        @POST @Path("a") public void account(Account a) { }
                        @GET @Path("n") public Named named() { return null; }
                        @POST @Path("n") public void named(Named n) { }
                        @GET @Path("u") public Upper upper() { return null; }
                        @POST @Path("u") public void upper(Upper u) { }
                        @GET @Path("o") public Noted noted() { return null; }
                        @GET @Path("c") public Conflict conflict() { return null; }
                        @POST @Path("c") public void conflict(Conflict c) { }
                        @GET @Path("k") public Compact compact() { return null; }
                        @POST @Path("k") public void compact(Compact c) { }
                        @GET @Path("p") public Pin pin() { return null; }
                        @POST @Path("p") public void pin(Pin p) { }
                    }
                    """),
            Map.entry("acc.Conflict", """
                    package acc;
                    public record Conflict(@jakarta.json.bind.annotation.JsonbProperty("b") String v) {
                        @jakarta.json.bind.annotation.JsonbProperty("a") @Override public String v() { return v; }
                    }
                    """),
            Map.entry("acc.StaticConflict", """
                    package acc;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticConflict(@jakarta.json.bind.annotation.JsonbProperty("b") String v) {
                        @jakarta.json.bind.annotation.JsonbProperty("a") @Override public String v() { return v; }
                    }
                    """),
            Map.entry("acc.Compact", """
                    package acc;
                    public record Compact(String login, @jakarta.json.bind.annotation.JsonbTransient String apiToken) {
                        public Compact { if (login == null) login = ""; }
                        @Override public String apiToken() { return apiToken; }
                    }
                    """),
            Map.entry("acc.StaticCompact", """
                    package acc;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticCompact(String login,
                                                @jakarta.json.bind.annotation.JsonbTransient String apiToken) {
                        public StaticCompact { if (login == null) login = ""; }
                    }
                    """),
            Map.entry("acc.Hide", """
                    package acc;
                    public class Hide implements jakarta.json.bind.serializer.JsonbSerializer<String> {
                        @Override
                        public void serialize(String s, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            g.write("****");
                        }
                    }
                    """),
            Map.entry("acc.Pin", """
                    package acc;
                    public record Pin(@jakarta.json.bind.annotation.JsonbTypeSerializer(Hide.class) String pin) {
                        @Override public String pin() { return pin; }
                    }
                    """),
            Map.entry("acc.Account", """
                    package acc;
                    public record Account(String login, @jakarta.json.bind.annotation.JsonbTransient String apiToken) {
                        @Override public String apiToken() { return apiToken; }
                    }
                    """),
            Map.entry("acc.StaticAccount", """
                    package acc;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticAccount(String login,
                                                @jakarta.json.bind.annotation.JsonbTransient String apiToken) {
                        @Override public String apiToken() { return apiToken; }
                    }
                    """),
            Map.entry("acc.Named", """
                    package acc;
                    public record Named(@jakarta.json.bind.annotation.JsonbProperty("full_name") String name) {
                        @Override public String name() { return name; }
                    }
                    """),
            Map.entry("acc.StaticNamed", """
                    package acc;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticNamed(@jakarta.json.bind.annotation.JsonbProperty("full_name") String name) {
                        @Override public String name() { return name; }
                    }
                    """),
            Map.entry("acc.UpperAdapter", """
                    package acc;
                    public class UpperAdapter implements jakarta.json.bind.adapter.JsonbAdapter<String, String> {
                        @Override public String adaptToJson(String s) { return s.toUpperCase(java.util.Locale.ROOT); }
                        @Override public String adaptFromJson(String s) { return s.toLowerCase(java.util.Locale.ROOT); }
                    }
                    """),
            Map.entry("acc.Upper", """
                    package acc;
                    public record Upper(@jakarta.json.bind.annotation.JsonbTypeAdapter(UpperAdapter.class) String code) {
                        @Override public String code() { return code; }
                    }
                    """),
            Map.entry("acc.Noted", """
                    package acc;
                    public record Noted(String title, @jakarta.json.bind.annotation.JsonbNillable String note) {
                        @Override public String note() { return note; }
                    }
                    """),
            Map.entry("acc.StaticNoted", """
                    package acc;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticNoted(String title, @jakarta.json.bind.annotation.JsonbNillable String note) {
                        @Override public String note() { return note; }
                    }
                    """));

    private static GeneratedBindings sources;
    private static Jsonb withBindings;

    @BeforeAll
    static void compile(@TempDir Path tmp) throws Exception {
        sources = GeneratedBindings.compile(tmp, SOURCES);
        withBindings = sources.jsonbWithBindings();
    }

    @AfterAll
    static void close() throws Exception {
        withBindings.close();
        sources.close();
    }

    /** {@code type} is written as {@code json} by its binding and through a {@code Jsonb} that uses it. */
    private static void assertWritten(String type, String json, Object value) throws Exception {
        assertTrue(sources.hasBinding(type), sources.notes()::toString);
        assertEquals(json, sources.writeStatic(type, value), type + " binding");
        assertEquals(json, withBindings.toJson(value, (Type) sources.type(type)), type + " with bindings");
    }

    private static Object read(String type, String json) throws Exception {
        return sources.readStatic(type, json);
    }

    private static Object component(Object value, String name) throws Exception {
        return value.getClass().getMethod(name).invoke(value);
    }

    @Test
    void aTransientComponentIsNeitherWrittenNorReadByARestBinding() throws Exception {
        assertWritten("acc.Account", "{\"login\":\"a\"}", sources.newInstance("acc.Account", "a", "secret"));
        Object read = read("acc.Account", "{\"login\":\"a\",\"apiToken\":\"x\"}");
        assertEquals("a", component(read, "login"));
        assertNull(component(read, "apiToken"));
    }

    @Test
    void aTransientComponentIsNeitherWrittenNorReadByAStaticBinding() throws Exception {
        assertWritten("acc.StaticAccount", "{\"login\":\"a\"}",
                sources.newInstance("acc.StaticAccount", "a", "secret"));
        Object read = read("acc.StaticAccount", "{\"login\":\"a\",\"apiToken\":\"x\"}");
        assertEquals("a", component(read, "login"));
        assertNull(component(read, "apiToken"));
    }

    @Test
    void aRenamedComponentKeepsItsNameInBothBindings() throws Exception {
        for (String type : new String[] {"acc.Named", "acc.StaticNamed"}) {
            assertWritten(type, "{\"full_name\":\"n\"}", sources.newInstance(type, "n"));
            assertEquals("n", component(read(type, "{\"full_name\":\"n\"}"), "name"));
        }
    }

    @Test
    void anAdaptedComponentGoesThroughItsAdapterInARestBinding() throws Exception {
        assertWritten("acc.Upper", "{\"code\":\"ABC\"}", sources.newInstance("acc.Upper", "abc"));
        assertEquals("abc", component(read("acc.Upper", "{\"code\":\"ABC\"}"), "code"));
    }

    @Test
    void aNillableComponentIsWrittenNullByBothBindings() throws Exception {
        for (String type : new String[] {"acc.Noted", "acc.StaticNoted"}) {
            assertWritten(type, "{\"title\":\"t\",\"note\":null}", sources.newInstance(type, "t", null));
        }
    }

    /** The accessor names the property "a", the component "b": the runtime and both bindings take "a". */
    @Test
    void theAccessorsNameWinsInTheRuntimeAndBothBindings() throws Exception {
        for (String type : new String[] {"acc.Conflict", "acc.StaticConflict"}) {
            Object value = sources.newInstance(type, "x");
            assertEquals("{\"a\":\"x\"}", sources.writeRuntime(type, value), type + " runtime");
            assertWritten(type, "{\"a\":\"x\"}", value);
            assertEquals("x", component(read(type, "{\"a\":\"x\",\"b\":\"y\"}"), "v"));
            assertEquals("x", component(sources.readRuntime(type, "{\"a\":\"x\",\"b\":\"y\"}"), "v"));
        }
    }

    @Test
    void aCompactConstructorKeepsTheComponentTransientInBothBindings() throws Exception {
        for (String type : new String[] {"acc.Compact", "acc.StaticCompact"}) {
            assertWritten(type, "{\"login\":\"a\"}", sources.newInstance(type, "a", "secret"));
            assertNull(component(read(type, "{\"login\":\"a\",\"apiToken\":\"x\"}"), "apiToken"));
        }
    }

    /** A component's serializer keeps the runtime, which calls it (BUG-20261212-37). */
    @Test
    void aComponentWithASerializerKeepsTheRuntimeWhichCallsIt() throws Exception {
        assertFalse(sources.hasBinding("acc.Pin"), sources.notes()::toString);
        Object value = sources.newInstance("acc.Pin", "1234");
        assertEquals("{\"pin\":\"****\"}", withBindings.toJson(value, (Type) sources.type("acc.Pin")));
    }

    @Test
    void theRuntimeAgrees() throws Exception {
        assertEquals("{\"login\":\"a\"}",
                sources.writeRuntime("acc.Account", sources.newInstance("acc.Account", "a", "secret")));
        assertEquals("{\"full_name\":\"n\"}",
                sources.writeRuntime("acc.Named", sources.newInstance("acc.Named", "n")));
        assertEquals("{\"code\":\"ABC\"}",
                sources.writeRuntime("acc.Upper", sources.newInstance("acc.Upper", "abc")));
    }
}
