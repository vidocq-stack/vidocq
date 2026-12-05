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

/**
 * A property the runtime hides stays hidden when a generated binding maps its type: the binding writes and reads
 * what the runtime does, or the type keeps the runtime. Each type holds a hidden value, "SECRET" unless set, that
 * no JSON may carry and no JSON may change.
 */
class HiddenPropertiesBindingsTest {

    private static final String SECRET = "SECRET";

    private static final Map<String, String> SOURCES = Map.ofEntries(
            Map.entry("hid.Resource", """
                    package hid;
                    import jakarta.ws.rs.*;
                    @Path("/hid")
                    public class Resource {
                        @GET @Path("card") public Card card() { return null; }
                        @POST @Path("card") public void card(Card c) { }
                        @GET @Path("static") public StaticCard staticCard() { return null; }
                        @GET @Path("secret") public WithSecret withSecret() { return null; }
                        @POST @Path("secret") public void withSecret(WithSecret w) { }
                    }
                    """),
            Map.entry("hid.HasPin", """
                    package hid;
                    public interface HasPin {
                        @jakarta.json.bind.annotation.JsonbTransient String pin();
                    }
                    """),
            Map.entry("hid.Card", """
                    package hid;
                    public record Card(String name, String pin) implements HasPin {
                        public Card() { this("n", "SECRET"); }
                        public String hidden() { return pin; }
                    }
                    """),
            Map.entry("hid.StaticCard", """
                    package hid;
                    @io.vidocq.champollion.jsonb.spi.JsonbStatic
                    public record StaticCard(String name, String pin) implements HasPin {
                        public StaticCard() { this("n", "SECRET"); }
                        public String hidden() { return pin; }
                    }
                    """),
            Map.entry("hid.Secretive", """
                    package hid;
                    public interface Secretive {
                        @jakarta.json.bind.annotation.JsonbTransient String getSecret();
                    }
                    """),
            Map.entry("hid.WithSecret", """
                    package hid;
                    public class WithSecret implements Secretive {
                        private String name = "n";
                        private String secret = "SECRET";
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        @Override public String getSecret() { return secret; }
                        public void setSecret(String secret) { this.secret = secret; }
                        public String hidden() { return secret; }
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

    /**
     * {@code type}, with a binding or not, writes and reads as the runtime does, and its hidden value, read by the
     * method {@code hidden()}, is neither written nor read from {@code json}.
     */
    private static void assertHidden(String type, String json) throws Exception {
        Class<?> c = sources.type(type);
        Object value = c.getDeclaredConstructor().newInstance();
        String written = withBindings.toJson(value, (Type) c);
        assertEquals(sources.writeRuntime(type, value), written, type + " written");
        assertFalse(written.contains(SECRET), written);
        if (sources.hasBinding(type)) {
            String direct = sources.writeStatic(type, value);
            assertFalse(direct.contains(SECRET), direct);
        }
        Object read = withBindings.fromJson(json, c);
        Object expected = c.getMethod("hidden").invoke(sources.readRuntime(type, json));
        assertEquals(expected, c.getMethod("hidden").invoke(read), type + " read");
    }

    @Test
    void aRecordAccessorThatImplementsATransientMethodIsHidden() throws Exception {
        assertHidden("hid.Card", "{\"name\":\"x\",\"pin\":\"0000\"}");
        assertFalse(sources.hasBinding("hid.Card"), sources.notes()::toString);
    }

    @Test
    void aStaticRecordAccessorThatImplementsATransientMethodIsHidden() throws Exception {
        assertHidden("hid.StaticCard", "{\"name\":\"x\",\"pin\":\"0000\"}");
    }

    @Test
    void aGetterThatImplementsATransientMethodIsHidden() throws Exception {
        assertHidden("hid.WithSecret", "{\"name\":\"x\",\"secret\":\"0000\"}");
    }
}
