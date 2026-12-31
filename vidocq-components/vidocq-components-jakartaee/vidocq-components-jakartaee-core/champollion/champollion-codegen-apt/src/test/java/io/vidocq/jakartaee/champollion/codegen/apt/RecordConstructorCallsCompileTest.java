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

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261222-02: with a REST resource in the compilation, the processor read the body of every method of every
 * compiled type, a record's constructors included, and asked the compiler for the element of each call. That made
 * javac attribute a compact or canonical constructor of a record before the compiler had checked its shape, and the
 * valid constructor was refused with "canonical constructor must not contain explicit constructor invocation".
 */
class RecordConstructorCallsCompileTest {

    private static final String RESOURCE = """
            package rec;
            import jakarta.ws.rs.*;
            @Path("/hello")
            public class HelloResource {
                @GET public String hello() { return "hello"; }
            }
            """;

    @Test
    void aCompactConstructorMayCallAMethod(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, Map.of(
                "rec.HelloResource", RESOURCE,
                "rec.NewBook", """
                        package rec;
                        public record NewBook(String title, int year) {
                            public NewBook {
                                if (title.isBlank()) throw new IllegalArgumentException("title");
                                title = title.strip();
                                java.util.Objects.requireNonNull(title);
                            }
                        }
                        """))) {
            assertEquals("t", out.newInstance("rec.NewBook", " t ", 1).getClass()
                    .getMethod("title").invoke(out.newInstance("rec.NewBook", " t ", 1)));
        }
    }

    @Test
    void anExplicitCanonicalConstructorMayCallAMethod(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, Map.of(
                "rec.HelloResource", RESOURCE,
                "rec.Tag", """
                        package rec;
                        public record Tag(String name) {
                            public Tag(String name) {
                                this.name = java.util.Objects.requireNonNull(name).strip();
                            }
                        }
                        """))) {
            assertEquals("t", out.type("rec.Tag").getMethod("name")
                    .invoke(out.newInstance("rec.Tag", " t ")));
        }
    }

    @Test
    void theOtherConstructorsAndMethodsOfARecordStillCompile(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, Map.of(
                "rec.HelloResource", RESOURCE,
                "rec.Line", """
                        package rec;
                        public record Line(String text, int n) {
                            public Line(String text) { this(text.strip(), text.length()); }
                            public static Line of(String text) { return new Line(text.strip()); }
                            public boolean blank() { return text.isBlank(); }
                            record Inner(String x) { Inner { x = x.strip(); } }
                        }
                        """))) {
            assertEquals(2, out.newInstance("rec.Line", " ab ", 2).getClass().getRecordComponents().length);
        }
    }

    @Test
    void aRecordInTheResourceItselfMayCallAMethod(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, Map.of(
                "rec.HelloResource", """
                        package rec;
                        import jakarta.ws.rs.*;
                        @Path("/hello")
                        public class HelloResource {
                            @GET public String hello() { return new Greeting(" hi ").text(); }
                            record Greeting(String text) { Greeting { text = text.strip(); } }
                        }
                        """))) {
            assertFalse(out.hasBinding("rec.HelloResource"), "a resource is not an entity");
        }
    }

    private static final Map<String, String> RESPONSE = Map.of(
            "jakarta.ws.rs.core.Response", """
                    package jakarta.ws.rs.core;
                    public abstract class Response {
                        public static ResponseBuilder ok(Object entity) { return null; }
                        public abstract static class ResponseBuilder { public abstract Response build(); }
                    }
                    """,
            "rec.Shelf", "package rec; public record Shelf(String name) {}");

    private static Map<String, String> with(Map<String, String> more) {
        Map<String, String> all = new java.util.HashMap<>(RESPONSE);
        all.putAll(more);
        return all;
    }

    @Test
    void aTypeThatHoldsSuchARecordIsNotReadAndSaysSo(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, with(Map.of(
                "rec.HelloResource", """
                        package rec;
                        import jakarta.ws.rs.*;
                        import jakarta.ws.rs.core.Response;
                        @Path("/hello")
                        public class HelloResource {
                            @GET public Response hello() {
                                return Response.ok(new Shelf(new Greeting(" hi ").text())).build();
                            }
                            record Greeting(String text) { Greeting { text = text.strip(); } }
                        }
                        """)))) {
            assertFalse(out.hasBinding("rec.Shelf"), "the body is not read: the compiler must not attribute it");
            assertTrue(out.notes().stream().anyMatch(n -> n.contains("BUG-20261222-02")), () -> out.notes().toString());
        }
    }

    @Test
    void aTypeThatExtendsOneThatHoldsSuchARecordIsNotRead(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, with(Map.of(
                "rec.Base", """
                        package rec;
                        public class Base {
                            record Greeting(String text) { Greeting { text = text.strip(); } }
                        }
                        """,
                "rec.HelloResource", """
                        package rec;
                        import jakarta.ws.rs.*;
                        import jakarta.ws.rs.core.Response;
                        @Path("/hello")
                        public class HelloResource extends Base {
                            @GET public Response hello() { return Response.ok(new Shelf("s")).build(); }
                        }
                        """)))) {
            assertTrue(out.notes().stream().anyMatch(n -> n.contains("BUG-20261222-02")), () -> out.notes().toString());
        }
    }

    @Test
    void anotherTypeIsStillReadForItsEntities(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, with(Map.of(
                "rec.Book", """
                        package rec;
                        public record Book(String title) {
                            public Book { title = title.strip(); }
                            public String shout() { return title.toUpperCase(); }
                        }
                        """,
                "rec.HelloResource", """
                        package rec;
                        import jakarta.ws.rs.*;
                        import jakarta.ws.rs.core.Response;
                        @Path("/hello")
                        public class HelloResource {
                            @GET public Response hello() { return Response.ok(new Shelf("s")).build(); }
                        }
                        """)))) {
            assertTrue(out.hasBinding("rec.Shelf"), () -> out.notes().toString());
        }
    }

    @Test
    void aRecordWithoutExplicitCanonicalConstructorDoesNotStopTheReading(@TempDir Path tmp) throws Exception {
        try (var out = GeneratedBindings.compile(tmp, with(Map.of(
                "rec.HelloResource", """
                        package rec;
                        import jakarta.ws.rs.*;
                        import jakarta.ws.rs.core.Response;
                        @Path("/hello")
                        public class HelloResource {
                            @GET public Response hello() {
                                return Response.ok(new Shelf(new Line(" a ").trimmed())).build();
                            }
                            record Line(String text) {
                                Line(String text, int n) { this(text.strip()); }
                                String trimmed() { return text.strip(); }
                            }
                        }
                        """)))) {
            assertTrue(out.hasBinding("rec.Shelf"), () -> out.notes().toString());
        }
    }
}
