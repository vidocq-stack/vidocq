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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the processor does with the records it cannot bind, the names it must escape, and the services file of an
 * incremental build: a compile error with a message, never an exception out of javac, nor a source that does not
 * compile, nor a stale service entry.
 */
@DisplayName("JsonbStaticProcessor — diagnostics and services file")
class JsonbStaticProcessorDiagnosticsTest {

    private static final String SERVICES = "META-INF/services/io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding";

    private record Compilation(boolean success, List<String> errors) {}

    private static Compilation compile(Path out, String... fqnAndSources) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Files.createDirectories(out);
        String cp = System.getProperty("java.class.path") + File.pathSeparator + out
                + File.pathSeparator + System.getProperty("jdk.module.path", "");
        List<JavaFileObject> sources = new ArrayList<>();
        for (int i = 0; i < fqnAndSources.length; i += 2) {
            String fqn = fqnAndSources[i];
            String content = fqnAndSources[i + 1];
            sources.add(new SimpleJavaFileObject(URI.create("string:///" + fqn.replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return content; }
            });
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            boolean ok = compiler.getTask(null, files, diagnostics,
                    List.of("-d", out.toString(), "--release", "25", "-cp", cp,
                            "-processor", JsonbStaticProcessor.class.getName()),
                    null, sources).call();
            List<String> errors = diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .map(d -> d.getMessage(Locale.ROOT)).toList();
            return new Compilation(ok, errors);
        }
    }

    @Test
    void a_nested_record_is_a_compile_error(@TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Outer", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                public class Outer {
                    @JsonbStatic
                    public record Inner(int x) {}
                }
                """);

        assertFalse(result.success());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("top-level")), result.errors()::toString);
    }

    /** A binding would write and read the record by its components, past what the class declares (BUG-20261210-26). */
    @Test
    void a_record_that_declares_its_serializer_adapter_or_deserializer_is_a_compile_error(@TempDir Path tmp)
            throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Masked", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                import jakarta.json.bind.annotation.JsonbTypeSerializer;
                @JsonbStatic
                @JsonbTypeSerializer(demo.Masked.Mask.class)
                public record Masked(String number) {
                    public static final class Mask implements jakarta.json.bind.serializer.JsonbSerializer<Masked> {
                        @Override
                        public void serialize(Masked m, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            g.write("****");
                        }
                    }
                }
                """, "demo.Adapted", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;
                @JsonbStatic
                @JsonbTypeAdapter(demo.Adapted.ToText.class)
                public record Adapted(String value) {
                    public static final class ToText implements jakarta.json.bind.adapter.JsonbAdapter<Adapted, String> {
                        @Override public String adaptToJson(Adapted a) { return "redacted"; }
                        @Override public Adapted adaptFromJson(String s) { return new Adapted(s); }
                    }
                }
                """);

        assertFalse(result.success());
        assertEquals(2, result.errors().stream().filter(e -> e.contains("only the runtime applies")).count(),
                result.errors()::toString);
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("@JsonbTypeSerializer")), result.errors()::toString);
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("@JsonbTypeAdapter")), result.errors()::toString);
    }

    /**
     * The runtime writes a record by the adapter or serializer one of its interfaces declares, at any depth; a binding
     * would write it by its components, also where the binding of another record calls it (BUG-20261210-109).
     */
    @Test
    void a_record_whose_interface_declares_a_serializer_or_an_adapter_is_a_compile_error(@TempDir Path tmp)
            throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Credential", """
                package demo;
                import jakarta.json.bind.annotation.JsonbTypeSerializer;
                @JsonbTypeSerializer(demo.Credential.Mask.class)
                public interface Credential {
                    final class Mask implements jakarta.json.bind.serializer.JsonbSerializer<Object> {
                        @Override
                        public void serialize(Object o, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            g.write("hidden");
                        }
                    }
                }
                """, "demo.Secret", """
                package demo;
                public interface Secret extends Credential {}
                """, "demo.Login", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                @JsonbStatic
                public record Login(String password) implements Secret {}
                """, "demo.Ticketed", """
                package demo;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;
                @JsonbTypeAdapter(demo.Ticketed.ToText.class)
                public interface Ticketed {
                    final class ToText implements jakarta.json.bind.adapter.JsonbAdapter<Ticketed, String> {
                        @Override public String adaptToJson(Ticketed t) { return "ticket"; }
                        @Override public Ticketed adaptFromJson(String s) { return null; }
                    }
                }
                """, "demo.Ticket", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                @JsonbStatic
                public record Ticket(String code) implements Ticketed {}
                """, "demo.Session", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                @JsonbStatic
                public record Session(String who, Login login) {}
                """, "demo.Roster", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                @JsonbStatic
                public record Roster(java.util.List<Login> logins) {}
                """, "demo.Booking", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                @JsonbStatic
                public record Booking(java.util.Optional<Ticket> ticket) {}
                """, "demo.Grade", """
                package demo;
                public enum Grade implements Ticketed { GOLD }
                """, "demo.Seat", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                @JsonbStatic
                public record Seat(java.util.Map<String, Grade> grades) {}
                """);

        assertFalse(result.success());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("demo.Login")
                && e.contains("interface demo.Credential carries @JsonbTypeSerializer")), result.errors()::toString);
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("demo.Ticket")
                && e.contains("interface demo.Ticketed carries @JsonbTypeAdapter")), result.errors()::toString);
        for (String component : List.of("component login: record demo.Login implements",
                "component logins: record demo.Login implements", "component ticket: record demo.Ticket implements")) {
            assertTrue(result.errors().stream().anyMatch(e -> e.contains(component)), result.errors()::toString);
        }
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("component grades: enum demo.Grade implements")),
                result.errors()::toString);
    }

    /**
     * A record that inherits a serializer from each of two unrelated interfaces is a compile error too: the runtime
     * refuses to write it (BUG-20261210-118).
     */
    @Test
    void a_record_whose_two_unrelated_interfaces_declare_a_serializer_is_a_compile_error(@TempDir Path tmp)
            throws IOException {
        String serializer = """
                package demo;
                @jakarta.json.bind.annotation.JsonbTypeSerializer(demo.%1$s.Mask.class)
                public interface %1$s {
                    final class Mask implements jakarta.json.bind.serializer.JsonbSerializer<Object> {
                        @Override
                        public void serialize(Object o, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            g.write("%1$s");
                        }
                    }
                }
                """;
        Compilation result = compile(tmp.resolve("out"), "demo.Wrapping", serializer.formatted("Wrapping"),
                "demo.Masking", serializer.formatted("Masking"), "demo.Login", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Login(String password) implements Wrapping, Masking {}
                """);

        assertFalse(result.success());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("demo.Login") && e.contains("only the runtime")),
                result.errors()::toString);
    }

    /**
     * The runtime writes a component through its adapter, serializer or number format, which the binding does not
     * apply: the binding would write the raw value, a masked card number in clear. The annotation counts on the
     * component, its accessor or its field (BUG-20261212-34, BUG-20261212-37).
     */
    @Test
    void a_component_with_an_adapter_a_serializer_or_a_number_format_is_a_compile_error(@TempDir Path tmp)
            throws IOException {
        String codecs = """
                package demo;
                public final class Codecs {
                    public static final class Mask implements jakarta.json.bind.adapter.JsonbAdapter<String, String> {
                        @Override public String adaptToJson(String s) { return "****"; }
                        @Override public String adaptFromJson(String s) { return s; }
                    }
                    public static final class Hide implements jakarta.json.bind.serializer.JsonbSerializer<String> {
                        @Override
                        public void serialize(String s, jakarta.json.stream.JsonGenerator g,
                                              jakarta.json.bind.serializer.SerializationContext ctx) {
                            g.write("****");
                        }
                    }
                    public static final class Read implements jakarta.json.bind.serializer.JsonbDeserializer<String> {
                        @Override
                        public String deserialize(jakarta.json.stream.JsonParser p,
                                                  jakarta.json.bind.serializer.DeserializationContext ctx,
                                                  java.lang.reflect.Type t) {
                            return p.getString();
                        }
                    }
                }
                """;
        Compilation result = compile(tmp.resolve("out"), "demo.Codecs", codecs, "demo.Card", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Card(@jakarta.json.bind.annotation.JsonbTypeAdapter(Codecs.Mask.class) String pan) {}
                """, "demo.OwnAccessor", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record OwnAccessor(@jakarta.json.bind.annotation.JsonbTypeAdapter(Codecs.Mask.class) String pan) {
                    @Override public String pan() { return pan; }
                }
                """, "demo.Hidden", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Hidden(@jakarta.json.bind.annotation.JsonbTypeSerializer(Codecs.Hide.class) String pin) {}
                """, "demo.Read", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Read(@jakarta.json.bind.annotation.JsonbTypeDeserializer(Codecs.Read.class) String v) {}
                """, "demo.Priced", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Priced(@jakarta.json.bind.annotation.JsonbNumberFormat("#0.00") double price) {}
                """);

        assertFalse(result.success());
        for (String expected : new String[] {"Card component pan carries @JsonbTypeAdapter",
                "OwnAccessor component pan carries @JsonbTypeAdapter",
                "Hidden component pin carries @JsonbTypeSerializer",
                "Read component v carries @JsonbTypeDeserializer",
                "Priced component price carries @JsonbNumberFormat"}) {
            assertTrue(result.errors().stream().anyMatch(e -> e.contains(expected)),
                    expected + " in " + result.errors());
        }
    }

    /**
     * The runtime formats a number component by a {@code @JsonbNumberFormat} it finds past the component too: on the
     * interface method its accessor implements, on the record type, on its package (BUG-20261215-11).
     */
    @Test
    void a_number_format_a_component_takes_from_its_interface_its_record_or_its_package_is_a_compile_error(
            @TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Priced", """
                package demo;
                public interface Priced { @jakarta.json.bind.annotation.JsonbNumberFormat("#0.00") double price(); }
                """, "demo.Item", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Item(double price) implements Priced {}
                """, "demo.Total", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                @jakarta.json.bind.annotation.JsonbNumberFormat("#0.00")
                public record Total(String label, double amount) {}
                """, "fmt.package-info", """
                @jakarta.json.bind.annotation.JsonbNumberFormat("#0.00")
                package fmt;
                """, "fmt.Rate", """
                package fmt;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Rate(long basisPoints) {}
                """);

        assertFalse(result.success());
        for (String expected : new String[] {
                "Item component price takes @JsonbNumberFormat from the interface method demo.Priced.price()",
                "Total component amount takes @JsonbNumberFormat from the record",
                "Rate component basisPoints takes @JsonbNumberFormat from the package fmt"}) {
            assertTrue(result.errors().stream().anyMatch(e -> e.contains(expected)),
                    expected + " in " + result.errors());
        }
        assertEquals(3, result.errors().size(), result.errors()::toString);
    }

    /**
     * The runtime writes the discriminator of a {@code @JsonbTypeInfo} the record or one of its interfaces, at any
     * depth, carries; the binding writes the components only (BUG-20261215-11).
     */
    @Test
    void a_record_under_a_type_info_is_a_compile_error(@TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Animal", """
                package demo;
                @jakarta.json.bind.annotation.JsonbTypeInfo(key = "@t", value = {
                        @jakarta.json.bind.annotation.JsonbSubtype(alias = "dog", type = Dog.class),
                        @jakarta.json.bind.annotation.JsonbSubtype(alias = "cat", type = Cat.class)})
                public interface Animal {}
                """, "demo.Pet", """
                package demo;
                public interface Pet extends Animal {}
                """, "demo.Dog", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Dog(String name) implements Animal {}
                """, "demo.Cat", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Cat(String name) implements Pet {}
                """, "demo.Shape", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                @jakarta.json.bind.annotation.JsonbTypeInfo(key = "@k")
                public record Shape(int sides) {}
                """);

        assertFalse(result.success());
        for (String expected : new String[] {
                "record demo.Dog implements interface demo.Animal carries @JsonbTypeInfo",
                "record demo.Cat implements interface demo.Animal carries @JsonbTypeInfo",
                "record demo.Shape carries @JsonbTypeInfo"}) {
            assertTrue(result.errors().stream().anyMatch(e -> e.contains(expected)),
                    expected + " in " + result.errors());
        }
    }

    /** A number format on a record or a package without a number component does not stop the binding. */
    @Test
    void a_number_format_of_a_record_without_a_number_compiles(@TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Label", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                @jakarta.json.bind.annotation.JsonbNumberFormat("#0.00")
                public record Label(String text, java.util.List<Double> history) {}
                """);

        assertTrue(result.success(), result.errors()::toString);
    }

    /** A format the runtime does not apply to the component's type does not stop the binding. */
    @Test
    void a_format_that_does_not_apply_to_the_component_compiles(@TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Labelled", """
                package demo;
                import jakarta.json.bind.annotation.*;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Labelled(@JsonbNumberFormat("#0.00") String label,
                                       @JsonbDateFormat("yyyy") String year) {}
                """);

        assertTrue(result.success(), result.errors()::toString);
    }

    /** A deserializer of an interface does not read a record named as itself: the record keeps its binding. */
    @Test
    void a_record_whose_interface_declares_a_deserializer_only_compiles(@TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Readable", """
                package demo;
                import jakarta.json.bind.annotation.JsonbTypeDeserializer;
                @JsonbTypeDeserializer(demo.Readable.Reader.class)
                public interface Readable {
                    final class Reader implements jakarta.json.bind.serializer.JsonbDeserializer<Readable> {
                        @Override
                        public Readable deserialize(jakarta.json.stream.JsonParser p,
                                                    jakarta.json.bind.serializer.DeserializationContext ctx,
                                                    java.lang.reflect.Type t) {
                            return null;
                        }
                    }
                }
                """, "demo.Note", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                @JsonbStatic
                public record Note(String text) implements Readable {}
                """);

        assertTrue(result.success(), result.errors()::toString);
    }

    @Test
    void a_property_name_with_a_quote_is_escaped(@TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Quoted", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                import jakarta.json.bind.annotation.JsonbProperty;
                @JsonbStatic
                public record Quoted(@JsonbProperty("a\\"b") String value) {}
                """);

        assertTrue(result.success(), result.errors()::toString);
    }

    @Test
    void two_components_with_the_same_json_name_are_a_compile_error(@TempDir Path tmp) throws IOException {
        Compilation result = compile(tmp.resolve("out"), "demo.Twice", """
                package demo;
                import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic;
                import jakarta.json.bind.annotation.JsonbProperty;
                @JsonbStatic
                public record Twice(@JsonbProperty("x") String a, @JsonbProperty("x") String b) {}
                """);

        assertFalse(result.success());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("\"x\"")), result.errors()::toString);
    }

    /** An incremental build keeps the entries of the bindings it did not regenerate, but not those of a record gone static-less. */
    @Test
    void an_incremental_build_drops_the_entry_of_a_record_no_longer_static(@TempDir Path tmp) throws IOException {
        Path out = tmp.resolve("out");
        assertTrue(compile(out, "demo.Kept", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Kept(int x) {}
                """, "demo.Dropped", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Dropped(int x) {}
                """).success());

        assertTrue(compile(out, "demo.Dropped", """
                package demo;
                public record Dropped(int x) {}
                """, "demo.Added", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Added(int x) {}
                """).success());

        List<String> entries = Files.readAllLines(out.resolve(SERVICES)).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("#")).sorted().toList();
        assertEquals(List.of("demo.Added$$Binding", "demo.Kept$$Binding"), entries);
    }

    /**
     * The services file and {@code META-INF/champollion/rest-bindings} list their entries by name: an incremental
     * build that adds {@code Alpha} after {@code Beta} writes what a full build of both writes. Their order followed
     * the history of the compilations, so {@code vidocq:dev} saw them change at a save that changed nothing, and
     * restarted the application layer (BUG-20261121-02).
     */
    @Test
    void an_incremental_build_lists_the_bindings_by_name(@TempDir Path tmp) throws IOException {
        Path out = tmp.resolve("out");
        assertTrue(compile(out, withJaxRs("demo.Beta", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Beta(int x) {}
                """, "demo.BetaResource", """
                package demo;
                @jakarta.ws.rs.Path("beta")
                public class BetaResource {
                    @jakarta.ws.rs.GET public BetaView get() { return null; }
                }
                """, "demo.BetaView", """
                package demo;
                public record BetaView(Beta beta) {}
                """)).success());
        assertTrue(compile(out, withJaxRs("demo.Alpha", """
                package demo;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record Alpha(int x) {}
                """, "demo.AlphaResource", """
                package demo;
                @jakarta.ws.rs.Path("alpha")
                public class AlphaResource {
                    @jakarta.ws.rs.GET public AlphaView get() { return null; }
                }
                """, "demo.AlphaView", """
                package demo;
                public record AlphaView(int x) {}
                """)).success());

        assertListedByName(out.resolve(SERVICES), 2);
        assertListedByName(out.resolve("META-INF/champollion/rest-bindings"), 2);
    }

    private static void assertListedByName(Path file, int atLeast) throws IOException {
        List<String> entries = Files.readAllLines(file).stream().filter(l -> !l.isBlank()).toList();
        assertTrue(entries.size() >= atLeast, file + ": " + entries);
        assertEquals(entries.stream().sorted().toList(), entries, file.getFileName() + " is not listed by name");
    }

    /** {@code fqnAndSources}, after the JAX-RS annotations the processor looks for. */
    private static String[] withJaxRs(String... fqnAndSources) {
        List<String> all = new ArrayList<>();
        new java.util.TreeMap<>(GeneratedBindings.JAXRS).forEach((fqn, source) -> {
            all.add(fqn);
            all.add(source);
        });
        all.addAll(List.of(fqnAndSources));
        return all.toArray(String[]::new);
    }
}
