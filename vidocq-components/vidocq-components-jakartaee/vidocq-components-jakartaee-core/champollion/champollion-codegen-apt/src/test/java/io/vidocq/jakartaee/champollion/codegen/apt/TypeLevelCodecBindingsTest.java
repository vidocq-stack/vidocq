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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A property whose type declares {@code @JsonbTypeAdapter}, {@code @JsonbTypeSerializer} or
 * {@code @JsonbTypeDeserializer} keeps the runtime, which applies it: an interface, an abstract class or an enum
 * mapped by the generated code would be written by its value (BUG-20261210-27, BUG-20261210-28).
 */
class TypeLevelCodecBindingsTest {

    private static final Map<String, String> SOURCES = Map.ofEntries(
            Map.entry("codec.Resource", """
                    package codec;
                    import jakarta.ws.rs.*;
                    @Path("/codec")
                    public class Resource {
                        @GET @Path("grant") public Grant grant() { return null; }
                        @GET @Path("account") public Account account() { return null; }
                        @GET @Path("vault") public Vault vault() { return null; }
                        @GET @Path("plain") public Plain plain() { return null; }
                        @GET @Path("session") public Session session() { return null; }
                        @GET @Path("login") public Login login() { return null; }
                    }
                    """),
            Map.entry("codec.Session", """
                    package codec;
                    public record Session(String who, Login login) {}
                    """),
            Map.entry("codec.Role", """
                    package codec;
                    @jakarta.json.bind.annotation.JsonbTypeAdapter(RoleAdapter.class)
                    public enum Role { USER, ADMIN }
                    """),
            Map.entry("codec.RoleAdapter", """
                    package codec;
                    public class RoleAdapter implements jakarta.json.bind.adapter.JsonbAdapter<Role, String> {
                        public String adaptToJson(Role r) { return "code-" + r.ordinal(); }
                        public Role adaptFromJson(String s) { return Role.USER; }
                    }
                    """),
            Map.entry("codec.Grant", """
                    package codec;
                    public record Grant(String who, Role role) {}
                    """),
            Map.entry("codec.Credential", """
                    package codec;
                    @jakarta.json.bind.annotation.JsonbTypeSerializer(Hidden.class)
                    public interface Credential { String getPassword(); }
                    """),
            Map.entry("codec.Login", """
                    package codec;
                    public class Login implements Credential {
                        public String getPassword() { return "pa55"; }
                    }
                    """),
            Map.entry("codec.Hidden", """
                    package codec;
                    public class Hidden implements jakarta.json.bind.serializer.JsonbSerializer<Credential> {
                        public void serialize(Credential c, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            g.write("hidden");
                        }
                    }
                    """),
            Map.entry("codec.Account", """
                    package codec;
                    public record Account(String who, Credential credential) {}
                    """),
            Map.entry("codec.Secret", """
                    package codec;
                    @jakarta.json.bind.annotation.JsonbTypeSerializer(SecretMask.class)
                    public abstract class Secret { public String value = "s3cr3t"; }
                    """),
            Map.entry("codec.Pin", """
                    package codec;
                    public class Pin extends Secret {}
                    """),
            Map.entry("codec.SecretMask", """
                    package codec;
                    public class SecretMask implements jakarta.json.bind.serializer.JsonbSerializer<Secret> {
                        public void serialize(Secret s, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            g.write("****");
                        }
                    }
                    """),
            Map.entry("codec.Vault", """
                    package codec;
                    public record Vault(java.util.List<Secret> secrets) {}
                    """),
            Map.entry("codec.Shade", """
                    package codec;
                    public interface Shade { String getName(); }
                    """),
            Map.entry("codec.Plain", """
                    package codec;
                    public record Plain(Shade shade) {}
                    """));

    @Test
    void a_property_typed_by_a_type_that_declares_a_codec_keeps_the_runtime(@TempDir Path tmp) throws Exception {
        try (GeneratedBindings b = GeneratedBindings.compile(tmp, SOURCES)) {
            Object grant = b.newInstance("codec.Grant", "eve", b.enumConstant("codec.Role", "ADMIN"));
            Object account = b.newInstance("codec.Account", "eve", b.type("codec.Login").getConstructor().newInstance());
            Object vault = b.newInstance("codec.Vault", List.of(b.type("codec.Pin").getConstructor().newInstance()));
            try (var jsonb = b.jsonbWithBindings()) {
                assertEquals("{\"who\":\"eve\",\"role\":\"code-1\"}", jsonb.toJson(grant));
                assertEquals("{\"who\":\"eve\",\"credential\":\"hidden\"}", jsonb.toJson(account));
                assertEquals("{\"secrets\":[\"****\"]}", jsonb.toJson(vault));
            }
            assertFalse(b.hasBinding("codec.Grant"), b.notes()::toString);
            assertFalse(b.hasBinding("codec.Account"), b.notes()::toString);
            assertFalse(b.hasBinding("codec.Vault"), b.notes()::toString);
            assertTrue(b.noted("codec.Grant", "@JsonbTypeAdapter"), b.notes()::toString);
            assertTrue(b.noted("codec.Account", "@JsonbTypeSerializer"), b.notes()::toString);
            // An interface that declares nothing is still mapped by the class of its value.
            assertTrue(b.hasBinding("codec.Plain"), b.notes()::toString);
        }
    }

    /** BUG-20261210-104: the serializer of an interface writes a class that implements it, wherever it appears. */
    @Test
    void a_class_that_implements_an_interface_declaring_a_codec_keeps_the_runtime(@TempDir Path tmp)
            throws Exception {
        try (GeneratedBindings b = GeneratedBindings.compile(tmp, SOURCES)) {
            Object login = b.type("codec.Login").getConstructor().newInstance();
            Object session = b.newInstance("codec.Session", "eve", login);
            try (var jsonb = b.jsonbWithBindings()) {
                assertEquals("\"hidden\"", jsonb.toJson(login));
                assertEquals("{\"who\":\"eve\",\"login\":\"hidden\"}", jsonb.toJson(session));
            }
            assertFalse(b.hasBinding("codec.Login"), b.notes()::toString);
            assertFalse(b.hasBinding("codec.Session"), b.notes()::toString);
            assertTrue(b.noted("codec.Login", "@JsonbTypeSerializer"), b.notes()::toString);
        }
    }

    @Test
    void a_static_record_holding_an_enum_that_declares_a_codec_is_a_compile_error(@TempDir Path tmp)
            throws Exception {
        List<String> errors = compileErrors(tmp, Map.of(
                "codec.Role", SOURCES.get("codec.Role"),
                "codec.RoleAdapter", SOURCES.get("codec.RoleAdapter"),
                "codec.Granted", """
                        package codec;
                        @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                        public record Granted(String who, java.util.List<Role> roles) {}
                        """));
        assertTrue(errors.stream().anyMatch(e -> e.contains("codec.Role") && e.contains("@JsonbTypeAdapter")),
                errors::toString);
    }

    /**
     * A {@code @JsonbStatic} record compiled apart, while its interface had no codec, then the interface takes a masking
     * serializer: the binding of a type a resource exchanges does not call the record's binding, nor does the runtime
     * use a binding of a record holding it (BUG-20261210-109).
     */
    @Test
    void a_static_record_compiled_before_its_interface_took_a_codec_keeps_the_runtime(@TempDir Path tmp)
            throws Exception {
        Path lib = compileLibraryWithoutCodec(tmp);
        try (GeneratedBindings b = GeneratedBindings.compile(tmp.resolve("app"), Map.of(
                "lib.Secret", MASKED_SECRET,
                "app.Visit", """
                        package app;
                        public record Visit(String where, lib.Pass pass) {}
                        """,
                "app.Resource", """
                        package app;
                        import jakarta.ws.rs.*;
                        @Path("/visit")
                        public class Resource {
                            @GET public Visit visit() { return null; }
                        }
                        """), List.of(), lib)) {
            Object pass = b.newInstance("lib.Pass", "pa55");
            Object visit = b.newInstance("app.Visit", "home", pass);
            Object pairValue = b.newInstance("lib.Pair", "eve", pass);
            try (var jsonb = b.jsonbWithBindings()) {
                assertEquals("\"hidden\"", jsonb.toJson(pass));
                assertEquals("{\"where\":\"home\",\"pass\":\"hidden\"}", jsonb.toJson(visit));
                assertEquals("{\"who\":\"eve\",\"pass\":\"hidden\"}", jsonb.toJson(pairValue));
            }
            assertTrue(b.notes().stream().anyMatch(n -> n.contains("lib.Pass") && n.contains("@JsonbTypeSerializer")),
                    b.notes()::toString);
        }
    }

    /**
     * The same library: a bean or a record of the application holds the record that holds the masked one. Their
     * bindings would call the binding of the holding record, which calls the masked record's (BUG-20261210-109). An
     * enum that implements the masked interface is written by its codec too, not by its name.
     */
    @Test
    void a_type_holding_a_static_record_that_holds_one_compiled_before_its_codec_keeps_the_runtime(
            @TempDir Path tmp) throws Exception {
        Path lib = compileLibraryWithoutCodec(tmp);
        try (GeneratedBindings b = GeneratedBindings.compile(tmp.resolve("app"), Map.of(
                "lib.Secret", MASKED_SECRET,
                "app.Visit", """
                        package app;
                        public class Visit {
                            private lib.Pair pair;
                            private java.util.List<lib.Pair> pairs;
                            public Visit() {}
                            public Visit(lib.Pair pair) { this.pair = pair; this.pairs = java.util.List.of(pair); }
                            public lib.Pair getPair() { return pair; }
                            public void setPair(lib.Pair p) { pair = p; }
                            public java.util.List<lib.Pair> getPairs() { return pairs; }
                            public void setPairs(java.util.List<lib.Pair> p) { pairs = p; }
                        }
                        """,
                "app.RVisit", """
                        package app;
                        public record RVisit(String where, lib.Pair pair) {}
                        """,
                "app.Grade", """
                        package app;
                        public enum Grade implements lib.Secret { GOLD }
                        """,
                "app.Card", """
                        package app;
                        public record Card(String who, Grade grade) {}
                        """,
                "app.Resource", """
                        package app;
                        import jakarta.ws.rs.*;
                        @Path("/visit")
                        public class Resource {
                            @GET public Visit visit() { return null; }
                            @GET @Path("r") public RVisit rvisit() { return null; }
                            @GET @Path("c") public Card card() { return null; }
                        }
                        """), List.of(), lib)) {
            Object pair = b.newInstance("lib.Pair", "eve", b.newInstance("lib.Pass", "pa55"));
            String pairJson = "{\"who\":\"eve\",\"pass\":\"hidden\"}";
            try (var jsonb = b.jsonbWithBindings()) {
                assertEquals("{\"pair\":" + pairJson + ",\"pairs\":[" + pairJson + "]}",
                        jsonb.toJson(b.newInstance("app.Visit", pair)));
                assertEquals("{\"where\":\"home\",\"pair\":" + pairJson + "}",
                        jsonb.toJson(b.newInstance("app.RVisit", "home", pair)));
                Object gold = b.type("app.Grade").getEnumConstants()[0];
                assertEquals("{\"who\":\"eve\",\"grade\":\"hidden\"}", jsonb.toJson(b.newInstance("app.Card", "eve", gold)));
            }
            for (String type : List.of("app.Visit", "app.RVisit", "app.Card")) {
                assertFalse(b.hasBinding(type), type);
            }
            assertTrue(b.notes().stream().anyMatch(n -> n.contains("lib.Pair") && n.contains("it holds lib.Pass")),
                    b.notes()::toString);
        }
    }

    private static final String MASKED_SECRET = """
            package lib;
            @jakarta.json.bind.annotation.JsonbTypeSerializer(lib.Secret.Mask.class)
            public interface Secret {
                final class Mask implements jakarta.json.bind.serializer.JsonbSerializer<Secret> {
                    @Override
                    public void serialize(Secret s, jakarta.json.stream.JsonGenerator g,
                                          jakarta.json.bind.serializer.SerializationContext ctx) {
                        g.write("hidden");
                    }
                }
            }
            """;

    /** {@code lib.Pass}, a {@code @JsonbStatic} record of {@code lib.Secret}, and {@code lib.Pair}, which holds it. */
    private static Path compileLibraryWithoutCodec(Path tmp) throws Exception {
        try (GeneratedBindings before = GeneratedBindings.compile(tmp.resolve("lib"), Map.of(
                "lib.Secret", "package lib; public interface Secret {}",
                "lib.Pass", """
                        package lib;
                        @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                        public record Pass(String password) implements Secret {}
                        """,
                "lib.Pair", """
                        package lib;
                        @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                        public record Pair(String who, Pass pass) {}
                        """))) {
            assertTrue(before.hasBinding("lib.Pass"));
            assertTrue(before.hasBinding("lib.Pair"));
            return before.out();
        }
    }

    private static List<String> compileErrors(Path tmp, Map<String, String> sources) throws Exception {
        Path out = tmp.resolve("out");
        Files.createDirectories(out);
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        List<JavaFileObject> files = new ArrayList<>();
        sources.forEach((fqn, source) -> files.add(new SimpleJavaFileObject(
                URI.create("string:///" + fqn.replace('.', '/') + JavaFileObject.Kind.SOURCE.extension),
                JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignore) { return source; }
        }));
        String cp = System.getProperty("java.class.path") + File.pathSeparator
                + System.getProperty("jdk.module.path", "");
        try (var fm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            boolean ok = compiler.getTask(null, fm, diagnostics, List.of("-d", out.toString(), "--release", "25",
                    "-cp", cp, "-processor", JsonbStaticProcessor.class.getName()), null, files).call();
            assertFalse(ok, "the compilation must fail");
        }
        return diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> d.getMessage(Locale.ROOT)).toList();
    }
}
