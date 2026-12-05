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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
                        @GET @Path("restricted") public Restricted restricted() { return null; }
                        @POST @Path("restricted") public void restricted(Restricted r) { }
                        @GET @Path("exposed") public Exposed exposed() { return null; }
                        @POST @Path("exposed") public void exposed(Exposed e) { }
                        @GET @Path("token") public TokenSub token() { return null; }
                        @POST @Path("token") public void token(TokenSub t) { }
                        @GET @Path("shadow") public Shadow shadow() { return null; }
                        @POST @Path("shadow") public void shadow(Shadow s) { }
                        @GET @Path("keyed") public Keyed keyed() { return null; }
                        @POST @Path("keyed") public void keyed(Keyed k) { }
                        @GET @Path("plain") public Plain plain() { return null; }
                    }
                    """),
            Map.entry("hid.Account", """
                    package hid;
                    public class Account {
                        private String name = "bob";
                        private String role = "SECRET";
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        public String getRole() { return role; }
                        public void setRole(String role) { this.role = role; }
                    }
                    """),
            Map.entry("hid.Restricted", """
                    package hid;
                    import jakarta.json.bind.annotation.JsonbTransient;
                    public class Restricted extends Account {
                        @JsonbTransient @Override public String getRole() { return super.getRole(); }
                        @JsonbTransient @Override public void setRole(String role) { super.setRole(role); }
                        public String hidden() { return super.getRole(); }
                    }
                    """),
            Map.entry("hid.Holder", """
                    package hid;
                    public class Holder {
                        protected transient String pin = "SECRET";
                        @jakarta.json.bind.annotation.JsonbTransient protected String secret = "SECRET";
                    }
                    """),
            Map.entry("hid.Exposed", """
                    package hid;
                    public class Exposed extends Holder {
                        private String name = "bob";
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        public String getPin() { return pin; }
                        public void setPin(String pin) { this.pin = pin; }
                        public String getSecret() { return secret; }
                        public void setSecret(String secret) { this.secret = secret; }
                        public String hidden() { return pin + "/" + secret; }
                    }
                    """),
            Map.entry("hid.TokenBase", """
                    package hid;
                    public class TokenBase {
                        private String name = "n";
                        protected String token = "SECRET";
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        @jakarta.json.bind.annotation.JsonbTransient public String getToken() { return token; }
                        public void setToken(String token) { this.token = token; }
                    }
                    """),
            Map.entry("hid.TokenSub", """
                    package hid;
                    public class TokenSub extends TokenBase {
                        @Override public String getToken() { return token; }
                        public String hidden() { return token; }
                    }
                    """),
            Map.entry("hid.PublicBase", """
                    package hid;
                    public class PublicBase {
                        public String code = "SECRET";
                    }
                    """),
            Map.entry("hid.Shadow", """
                    package hid;
                    public class Shadow extends PublicBase {
                        public String name = "n";
                        protected String getCode() { return code; }
                        public String hidden() { return code; }
                    }
                    """),
            Map.entry("hid.Keyed", """
                    package hid;
                    public class Keyed {
                        public static String key = "static";
                        private String value = "SECRET";
                        private String name = "n";
                        public String getKey() { return value; }
                        public void setKey(String key) { this.value = key; }
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        public String hidden() { return value; }
                    }
                    """),
            Map.entry("hid.Base", """
                    package hid;
                    public class Base {
                        private String name = "n";
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                    }
                    """),
            Map.entry("hid.Plain", """
                    package hid;
                    public class Plain extends Base {
                        private String label = "l";
                        public String getLabel() { return label; }
                        public void setLabel(String label) { this.label = label; }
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

    @Test
    void accessorsASubclassOverridesAsTransientAreHidden() throws Exception {
        assertHidden("hid.Restricted", "{\"name\":\"x\",\"role\":\"admin\"}");
        assertTrue(sources.noted("hid.Restricted", "\"role\""), sources.notes()::toString);
    }

    @Test
    void accessorsOverATransientFieldOfASuperclassAreHidden() throws Exception {
        assertHidden("hid.Exposed", "{\"name\":\"x\",\"pin\":\"0000\",\"secret\":\"0000\"}");
        assertTrue(sources.noted("hid.Exposed", "\"pin\""), sources.notes()::toString);
    }

    @Test
    void anOverrideOfATransientGetterOfASuperclassIsHidden() throws Exception {
        assertHidden("hid.TokenSub", "{\"name\":\"x\",\"token\":\"0000\"}");
    }

    @Test
    void aPublicFieldOfASuperclassANonPublicGetterHidesIsHidden() throws Exception {
        assertHidden("hid.Shadow", "{\"name\":\"x\",\"code\":\"0000\"}");
    }

    @Test
    void accessorsOverAStaticFieldAreHidden() throws Exception {
        assertHidden("hid.Keyed", "{\"name\":\"x\",\"key\":\"0000\"}");
    }

    @Test
    void propertiesSpreadOverAHierarchyThatHidesNothingStillGetABinding() {
        assertTrue(sources.hasBinding("hid.Plain"), sources.notes()::toString);
    }
}
