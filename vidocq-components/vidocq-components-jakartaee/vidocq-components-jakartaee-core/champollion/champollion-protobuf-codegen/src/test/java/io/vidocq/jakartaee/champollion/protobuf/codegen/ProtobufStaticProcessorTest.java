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
package io.vidocq.jakartaee.champollion.protobuf.codegen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.vidocq.jakartaee.champollion.protobuf.Parser;
import io.vidocq.jakartaee.champollion.protobuf.ParserProvider;
import io.vidocq.jakartaee.champollion.protobuf.Protobuf;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link ProtobufStaticProcessor} via une compilation sur disque temporaire
 * (TempDir JUnit) — l'APT écrit ses sources générées et le service file dans
 * le {@code SOURCE_OUTPUT} / {@code CLASS_OUTPUT} qu'on examine ensuite.
 */
class ProtobufStaticProcessorTest {

    private static final String PERSON_SRC = """
            package io.test;

            import io.vidocq.jakartaee.champollion.protobuf.FieldType;
            import io.vidocq.jakartaee.champollion.protobuf.Message;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic;
            import java.util.List;

            @ProtobufStatic
            @ProtobufMessage("io.test.Person")
            public record Person(
                @ProtobufField(number = 1, type = FieldType.STRING) String name,
                @ProtobufField(number = 2, type = FieldType.INT32) int age,
                @ProtobufField(number = 3, type = FieldType.STRING) List<String> tags
            ) implements Message {}
            """;

    @Nested
    @DisplayName("APT @ProtobufStatic — emission sources + service file")
    class Generation {

        @Test
        void generates_parser_and_provider_sources(@TempDir Path tmp) throws Exception {
            CompileResult r = compile(tmp, Map.of("io.test.Person", PERSON_SRC));
            // Sources générées dans tmp/sources-gen
            assertTrue(Files.exists(r.sourcesOutput.resolve("io/test/Person$$Parser.java")),
                    "Parser source missing");
            assertTrue(Files.exists(r.sourcesOutput.resolve("io/test/Person$$ParserProvider.java")),
                    "ParserProvider source missing");
        }

        @Test
        void service_file_lists_provider(@TempDir Path tmp) throws Exception {
            CompileResult r = compile(tmp, Map.of("io.test.Person", PERSON_SRC));
            Path svc = r.classesOutput.resolve("META-INF/services/io.vidocq.jakartaee.champollion.protobuf.ParserProvider");
            assertTrue(Files.exists(svc), "service file missing at " + svc);
            String content = Files.readString(svc);
            assertTrue(content.contains("io.test.Person$$ParserProvider"), content);
        }

        @Test
        void an_incremental_build_keeps_the_providers_of_the_records_it_did_not_compile(@TempDir Path tmp)
                throws Exception {
            compile(tmp, Map.of("io.test.Person", PERSON_SRC, "io.test.Scores", SCORES_SRC));

            CompileResult r = compile(tmp, Map.of("io.test.Scores", SCORES_SRC));

            assertEquals(List.of("io.test.Person$$ParserProvider", "io.test.Scores$$ParserProvider"),
                    Files.readAllLines(r.classesOutput.resolve(SERVICES)).stream().sorted().toList());
        }

        @Test
        void an_incremental_build_drops_the_provider_of_a_removed_record(@TempDir Path tmp) throws Exception {
            // An IDE compiles the changed sources only, and deletes the classes of a removed source and the files a
            // processor generated from it: the services file must not keep a provider that is gone
            // (BUG-20261222-52).
            CompileResult first = compile(tmp, Map.of("io.test.Person", PERSON_SRC, "io.test.Scores", SCORES_SRC));
            try (Stream<Path> classes = Files.list(first.classesOutput.resolve("io/test"))) {
                for (Path f : classes.filter(f -> f.getFileName().toString().startsWith("Person")).toList()) {
                    Files.delete(f);
                }
            }

            CompileResult r = compile(tmp, Map.of("io.test.Scores", SCORES_SRC));

            assertEquals(List.of("io.test.Scores$$ParserProvider"),
                    Files.readAllLines(r.classesOutput.resolve(SERVICES)));
        }

        @Test
        void generated_parser_compiles_and_roundtrips(@TempDir Path tmp) throws Exception {
            CompileResult r = compile(tmp, Map.of("io.test.Person", PERSON_SRC));

            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Class<?> personClass = cl.loadClass("io.test.Person");
                Object person = personClass.getDeclaredConstructors()[0]
                        .newInstance("alice", 30, List.of("a", "b"));

                byte[] bytes = Protobuf.toByteArray(person);
                Object back = Protobuf.parser(personClass).parseFrom(bytes);
                assertEquals(person, back);
            }
        }

        @Test
        void the_static_parser_is_found_in_the_class_loader_of_its_type(@TempDir Path tmp) throws Exception {
            // The context class loader does not see the type's services file: its own class loader does. The
            // parser is looked up once per class, so it must not depend on the context of the first call
            // (BUG-20261209-125).
            CompileResult r = compile(tmp, Map.of("io.test.Person", PERSON_SRC));
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Class<?> personClass = cl.loadClass("io.test.Person");
                Parser<?> parser = Protobuf.parser(personClass);
                assertEquals("io.test.Person$$Parser", parser.getClass().getName());
                assertSame(parser, Protobuf.parser(personClass));
            }
        }

        @Test
        void generated_parser_reads_packed_repeated_scalars(@TempDir Path tmp) throws Exception {
            // Encoding §packed: repeated scalars arrive as one length-delimited payload.
            CompileResult r = compile(tmp, Map.of("io.test.Scores", SCORES_SRC));
            String parser = Files.readString(r.sourcesOutput.resolve("io/test/Scores$$Parser.java"));
            assertTrue(parser.contains("in.pushLimit(sz)"), parser);

            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Class<?> scoresClass = cl.loadClass("io.test.Scores");
                Object scores = scoresClass.getDeclaredConstructors()[0].newInstance(List.of(3, 270, 86942));
                Object back = Protobuf.parser(scoresClass).parseFrom(Protobuf.toByteArray(scores));
                assertEquals(scores, back);
            }
        }

        @Test
        void a_nested_runtime_message_counts_against_the_recursion_limit(@TempDir Path tmp) throws Exception {
            // BUG-20261204-10: the static parser hands its nested Value to the reflective runtime, which
            // must read the singular messages of Value in place, under the depth of the stream it was given.
            CompileResult r = compile(tmp, Map.of("io.test.Holder", HOLDER_SRC));
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Class<?> holderClass = cl.loadClass("io.test.Holder");
                java.lang.reflect.Constructor<?> ctor = holderClass.getDeclaredConstructors()[0];
                Object within = ctor.newInstance(nestedValue(40));
                assertEquals(within, Protobuf.parser(holderClass).parseFrom(Protobuf.toByteArray(within)));

                byte[] past = Protobuf.toByteArray(ctor.newInstance(nestedValue(50)));
                org.junit.jupiter.api.Assertions.assertThrows(
                        io.vidocq.jakartaee.champollion.protobuf.MalformedProtobufException.class,
                        () -> Protobuf.parser(holderClass).parseFrom(past));
            }
        }

        @Test
        void a_failed_nested_parse_gives_back_its_depth(@TempDir Path tmp) throws Exception {
            // BUG-20261209-127: the generated readNested gave back neither the depth nor the limit it took when
            // the nested parse failed, so a caller reading on from the stream had a smaller limit.
            CompileResult r = compile(tmp, Map.of("io.test.Holder", HOLDER_SRC));
            String parserSource = Files.readString(r.sourcesOutput.resolve("io/test/Holder$$Parser.java"));
            assertTrue(parserSource.contains("finally"), parserSource);
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Class<?> holderClass = cl.loadClass("io.test.Holder");
                Parser<?> parser = Protobuf.parser(holderClass);
                assertEquals("io.test.Holder$$Parser", parser.getClass().getName());
                java.lang.reflect.Constructor<?> ctor = holderClass.getDeclaredConstructors()[0];
                // The innermost Value ends with number_value (field 2, FIXED64): sent as FIXED32, it fails.
                byte[] bad = Protobuf.toByteArray(ctor.newInstance(nestedValue(10)));
                assertEquals(0x11, bad[bad.length - 9]);
                bad[bad.length - 9] = 0x15;
                // The innermost Value of nestedValue(49) is 99 levels down: it fits a limit of 99 exactly.
                Object atLimit = ctor.newInstance(nestedValue(49));
                byte[] good = Protobuf.toByteArray(atLimit);
                java.io.ByteArrayOutputStream stream = new java.io.ByteArrayOutputStream();
                var out = io.vidocq.jakartaee.champollion.protobuf.CodedOutputStream.newInstance(stream);
                for (byte[] m : new byte[][] {bad, good}) {
                    out.writeRawVarint32(m.length);
                    out.writeRawBytes(m, 0, m.length);
                }
                out.flush();

                var in = io.vidocq.jakartaee.champollion.protobuf.CodedInputStream.newInstance(stream.toByteArray());
                in.setRecursionLimit(99);
                int old = in.pushLimit(in.readRawVarint32());
                org.junit.jupiter.api.Assertions.assertThrows(
                        io.vidocq.jakartaee.champollion.protobuf.MalformedProtobufException.class, () -> parser.parseFrom(in));
                in.skipRawBytes(in.getBytesUntilLimit());
                in.popLimit(old);
                old = in.pushLimit(in.readRawVarint32());
                assertEquals(atLimit, parser.parseFrom(in));
                in.popLimit(old);
            }
        }

        /** A Value nested {@code levels} times through list_value: two messages per level. */
        private static io.vidocq.jakartaee.champollion.protobuf.wkt.Value nestedValue(int levels) {
            var v = io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofNumber(1);
            for (int i = 0; i < levels; i++) {
                v = io.vidocq.jakartaee.champollion.protobuf.wkt.Value.ofList(
                        new io.vidocq.jakartaee.champollion.protobuf.wkt.ListValue(List.of(v)));
            }
            return v;
        }
    }

    private static final String HOLDER_SRC = """
            package io.test;

            import io.vidocq.jakartaee.champollion.protobuf.FieldType;
            import io.vidocq.jakartaee.champollion.protobuf.Message;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic;
            import io.vidocq.jakartaee.champollion.protobuf.wkt.Value;

            @ProtobufStatic
            @ProtobufMessage("io.test.Holder")
            public record Holder(
                @ProtobufField(number = 1, type = FieldType.MESSAGE) Value value
            ) implements Message {}
            """;

    private static final String ALL_TYPES_SRC = """
            package io.test;

            import io.vidocq.jakartaee.champollion.protobuf.FieldType;
            import io.vidocq.jakartaee.champollion.protobuf.Message;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic;
            import java.util.List;

            @ProtobufStatic
            @ProtobufMessage("io.test.AllTypes")
            public record AllTypes(
                @ProtobufField(number = 1, type = FieldType.INT64) long i64,
                @ProtobufField(number = 2, type = FieldType.UINT32) int u32,
                @ProtobufField(number = 3, type = FieldType.UINT64) long u64,
                @ProtobufField(number = 4, type = FieldType.SINT32) int s32,
                @ProtobufField(number = 5, type = FieldType.SINT64) long s64,
                @ProtobufField(number = 6, type = FieldType.FIXED32) int f32,
                @ProtobufField(number = 7, type = FieldType.SFIXED32) int sf32,
                @ProtobufField(number = 8, type = FieldType.FLOAT) float flt,
                @ProtobufField(number = 9, type = FieldType.FIXED64) long f64,
                @ProtobufField(number = 10, type = FieldType.SFIXED64) long sf64,
                @ProtobufField(number = 11, type = FieldType.DOUBLE) double dbl,
                @ProtobufField(number = 12, type = FieldType.BOOL) boolean flag,
                @ProtobufField(number = 13, type = FieldType.BYTES) byte[] blob,
                @ProtobufField(number = 14, type = FieldType.ENUM) Level level,
                @ProtobufField(number = 15, type = FieldType.MESSAGE) Point point,
                @ProtobufField(number = 16, type = FieldType.INT32, explicitPresence = true) Integer maybe,
                @ProtobufField(number = 17, type = FieldType.INT64) Long boxed,
                @ProtobufField(number = 18, type = FieldType.DOUBLE) List<Double> doubles,
                @ProtobufField(number = 19, type = FieldType.BOOL) List<Boolean> flags,
                @ProtobufField(number = 20, type = FieldType.MESSAGE) List<Point> points,
                @ProtobufField(number = 21, type = FieldType.FLOAT) List<Float> floats,
                @ProtobufField(number = 22, type = FieldType.INT64) List<Long> longs
            ) implements Message {}
            """;

    private static final String LEVEL_SRC = """
            package io.test;

            public enum Level { LOW, HIGH }
            """;

    private static final String POINT_SRC = """
            package io.test;

            import io.vidocq.jakartaee.champollion.protobuf.FieldType;
            import io.vidocq.jakartaee.champollion.protobuf.Message;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;

            @ProtobufMessage("io.test.Point")
            public record Point(@ProtobufField(number = 1, type = FieldType.INT32) int x) implements Message {}
            """;

    @Nested
    @DisplayName("APT @ProtobufStatic — every field type, and the elements it refuses")
    class FieldTypes {

        @Test
        void generated_parser_reads_every_field_type(@TempDir Path tmp) throws Exception {
            CompileResult r = compile(tmp, Map.of("io.test.AllTypes", ALL_TYPES_SRC, "io.test.Level", LEVEL_SRC,
                    "io.test.Point", POINT_SRC));
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Class<?> type = cl.loadClass("io.test.AllTypes");
                Class<?> point = cl.loadClass("io.test.Point");
                Object p1 = point.getDeclaredConstructors()[0].newInstance(1);
                Object p2 = point.getDeclaredConstructors()[0].newInstance(2);
                Object high = cl.loadClass("io.test.Level").getEnumConstants()[1];
                Object value = type.getDeclaredConstructors()[0].newInstance(
                        -1L, -1, -1L, -2, -3L, -4, -5, 1.5f, -6L, -7L, 2.5, true, new byte[] {9}, high, p1, 0, 8L,
                        List.of(0.5, -0.5), List.of(true, false), List.of(p1, p2), List.of(3.5f), List.of(-9L, 9L));
                byte[] bytes = Protobuf.toByteArray(value);

                Parser<?> generated = (Parser<?>) cl.loadClass("io.test.AllTypes$$Parser")
                        .getDeclaredConstructor().newInstance();
                Object back = generated.parseFrom(bytes);
                assertArrayEquals(bytes, Protobuf.toByteArray(back));
                assertEquals(high, type.getMethod("level").invoke(back));
                assertEquals(0, type.getMethod("maybe").invoke(back));
                assertEquals(List.of(p1, p2), type.getMethod("points").invoke(back));

                Object empty = generated.parseFrom(new byte[0]);
                assertNull(type.getMethod("maybe").invoke(empty));
                assertNull(type.getMethod("boxed").invoke(empty));
                assertEquals(cl.loadClass("io.test.Level").getEnumConstants()[0], type.getMethod("level").invoke(empty));
            }
        }

        /**
         * BUG-20261210-62: each field accepts only the wire type of its type (and, for a packable repeated field, the
         * packed form), as the runtime binding does. A VARINT where a string is expected was read as a length, and
         * the bytes after it taken for the string.
         */
        @Test
        void generated_parser_refuses_a_field_of_the_wrong_wire_type(@TempDir Path tmp) throws Exception {
            CompileResult r = compile(tmp, Map.of("io.test.AllTypes", ALL_TYPES_SRC, "io.test.Level", LEVEL_SRC,
                    "io.test.Point", POINT_SRC));
            // Wire types each field accepts, by field number: 0 VARINT, 1 FIXED64, 2 LEN, 5 FIXED32.
            Map<Integer, List<Integer>> accepted = new java.util.TreeMap<>();
            for (int n : new int[] {1, 2, 3, 4, 5, 12, 14, 16, 17}) accepted.put(n, List.of(0));
            for (int n : new int[] {6, 7, 8}) accepted.put(n, List.of(5));
            for (int n : new int[] {9, 10, 11}) accepted.put(n, List.of(1));
            for (int n : new int[] {13, 15, 20}) accepted.put(n, List.of(2));
            accepted.put(18, List.of(1, 2));
            accepted.put(19, List.of(0, 2));
            accepted.put(21, List.of(5, 2));
            accepted.put(22, List.of(0, 2));
            byte[][] payloads = new byte[6][];
            payloads[0] = new byte[] {0x01};
            payloads[1] = new byte[8];
            payloads[2] = new byte[] {0x01, 0x00};
            payloads[5] = new byte[4];
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Parser<?> generated = (Parser<?>) cl.loadClass("io.test.AllTypes$$Parser")
                        .getDeclaredConstructor().newInstance();
                int refused = 0;
                for (var field : accepted.entrySet()) {
                    for (int wireType : new int[] {0, 1, 2, 5}) {
                        if (field.getValue().contains(wireType)) continue;
                        int tag = (field.getKey() << 3) | wireType;
                        // A field number past 15 takes a tag of two bytes.
                        byte[] tagBytes = tag < 0x80 ? new byte[] {(byte) tag}
                                : new byte[] {(byte) ((tag & 0x7f) | 0x80), (byte) (tag >>> 7)};
                        byte[] bytes = new byte[tagBytes.length + payloads[wireType].length];
                        System.arraycopy(tagBytes, 0, bytes, 0, tagBytes.length);
                        System.arraycopy(payloads[wireType], 0, bytes, tagBytes.length, payloads[wireType].length);
                        assertWrongWireType(generated, bytes, "field " + field.getKey() + ", wire type " + wireType);
                        refused++;
                    }
                }
                assertEquals(22 * 4 - 26, refused);
            }
        }

        @Test
        void generated_parser_does_not_read_a_varint_as_a_string_length(@TempDir Path tmp) throws Exception {
            CompileResult r = compile(tmp, Map.of("io.test.Person", PERSON_SRC));
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Parser<?> generated = (Parser<?>) cl.loadClass("io.test.Person$$Parser")
                        .getDeclaredConstructor().newInstance();
                // name (1, STRING) sent as VARINT 5, then "ABCDE": read before as the name "ABCDE".
                assertWrongWireType(generated, new byte[] {0x08, 0x05, 'A', 'B', 'C', 'D', 'E'}, "name");
                // tags (3, repeated STRING) sent as FIXED32.
                assertWrongWireType(generated, new byte[] {0x1d, 'A', 'B', 'C', 'D'}, "tags");
            }
        }

        /**
         * BUG-20261210-62: the generated parser had no reader for a map entry; it assigned null without consuming the
         * entry, whose bytes were then read as fields. A map field is a compile error that names it, and no parser is
         * generated.
         */
        @Test
        void a_map_field_is_refused_at_compile_time(@TempDir Path tmp) throws Exception {
            String src = """
                    package io.test;

                    import io.vidocq.jakartaee.champollion.protobuf.FieldType;
                    import io.vidocq.jakartaee.champollion.protobuf.Message;
                    import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
                    import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;
                    import io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic;

                    @ProtobufStatic
                    @ProtobufMessage("io.test.Counts")
                    public record Counts(
                        @ProtobufField(number = 1, type = FieldType.STRING) String name,
                        @ProtobufField(number = 2, type = FieldType.MAP, mapValue = FieldType.INT32)
                        java.util.Map byName
                    ) implements Message {}
                    """;
            Attempt attempt = attempt(tmp, Map.of("io.test.Counts", src));
            assertFalse(attempt.ok());
            assertTrue(attempt.diagnostics().contains("@ProtobufStatic does not support map fields: byName"),
                    attempt.diagnostics());
            assertFalse(Files.exists(attempt.result().sourcesOutput().resolve("io/test/Counts$$Parser.java")));
        }

        private static void assertWrongWireType(Parser<?> parser, byte[] bytes, String what) {
            var e = org.junit.jupiter.api.Assertions.assertThrows(
                    io.vidocq.jakartaee.champollion.protobuf.MalformedProtobufException.class, () -> parser.parseFrom(bytes),
                    what);
            assertTrue(e.getMessage().contains("invalid wire type"), what + ": " + e.getMessage());
        }

        @Test
        void the_provider_answers_only_for_its_own_type(@TempDir Path tmp) throws Exception {
            CompileResult r = compile(tmp, Map.of("io.test.Person", PERSON_SRC));
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                ParserProvider provider = (ParserProvider) cl.loadClass("io.test.Person$$ParserProvider")
                        .getDeclaredConstructor().newInstance();
                assertNotNull(provider.parserFor(cl.loadClass("io.test.Person")));
                assertNull(provider.parserFor(String.class));
            }
        }

        @Test
        void a_record_in_the_unnamed_package_gets_unqualified_classes(@TempDir Path tmp) throws Exception {
            String src = PERSON_SRC.replace("package io.test;", "").replace("io.test.Person", "Person");
            CompileResult r = compile(tmp, Map.of("Person", src));
            assertTrue(Files.exists(r.sourcesOutput.resolve("Person$$Parser.java")));
            String services = Files.readString(
                    r.classesOutput.resolve("META-INF/services/io.vidocq.jakartaee.champollion.protobuf.ParserProvider"));
            assertEquals("Person$$ParserProvider\n", services);
        }

        @Test
        void generated_parser_decodes_enums_by_their_declared_number(@TempDir Path tmp) throws Exception {
            String status = """
                    package io.test;

                    import io.vidocq.jakartaee.champollion.protobuf.ProtoEnumValue;

                    public enum Status {
                        @ProtoEnumValue(0) NONE,
                        @ProtoEnumValue(7) ACTIVE,
                        @ProtoEnumValue(-1) BROKEN
                    }
                    """;
            String account = """
                    package io.test;

                    import io.vidocq.jakartaee.champollion.protobuf.FieldType;
                    import io.vidocq.jakartaee.champollion.protobuf.Message;
                    import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
                    import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;
                    import io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic;
                    import java.util.List;

                    @ProtobufStatic
                    @ProtobufMessage("io.test.Account")
                    public record Account(
                        @ProtobufField(number = 1, type = FieldType.ENUM) Status status,
                        @ProtobufField(number = 2, type = FieldType.ENUM) List<Status> history
                    ) implements Message {}
                    """;
            CompileResult r = compile(tmp, Map.of("io.test.Status", status, "io.test.Account", account));
            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{r.classesOutput.toUri().toURL()},
                    ProtobufStaticProcessorTest.class.getClassLoader())) {
                Object[] constants = cl.loadClass("io.test.Status").getEnumConstants();
                Object value = cl.loadClass("io.test.Account").getDeclaredConstructors()[0]
                        .newInstance(constants[1], List.of(constants[2], constants[0], constants[1]));
                Parser<?> generated = (Parser<?>) cl.loadClass("io.test.Account$$Parser")
                        .getDeclaredConstructor().newInstance();
                assertEquals(value, generated.parseFrom(Protobuf.toByteArray(value)));
                // number 1 is the ordinal of ACTIVE, but no constant declares it: unknown, read as null
                Object unknown = generated.parseFrom(new byte[] {0x08, 0x01});
                assertNull(unknown.getClass().getMethod("status").invoke(unknown));
            }
        }

        @Test
        void only_records_are_accepted(@TempDir Path tmp) throws Exception {
            String src = """
                    package io.test;

                    @io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic
                    public class NotARecord {}
                    """;
            Attempt attempt = attempt(tmp, Map.of("io.test.NotARecord", src));
            assertFalse(attempt.ok());
            assertTrue(attempt.diagnostics().contains("@ProtobufStatic only supports records."), attempt.diagnostics());
        }

        @Test
        void the_record_must_be_a_protobuf_message(@TempDir Path tmp) throws Exception {
            String src = """
                    package io.test;

                    @io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic
                    public record Plain(int x) {}
                    """;
            Attempt attempt = attempt(tmp, Map.of("io.test.Plain", src));
            assertFalse(attempt.ok());
            assertTrue(attempt.diagnostics().contains("must also be @ProtobufMessage"), attempt.diagnostics());
        }
    }

    private static final String SCORES_SRC = """
            package io.test;

            import io.vidocq.jakartaee.champollion.protobuf.FieldType;
            import io.vidocq.jakartaee.champollion.protobuf.Message;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;
            import io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic;
            import java.util.List;

            @ProtobufStatic
            @ProtobufMessage("io.test.Scores")
            public record Scores(
                @ProtobufField(number = 1, type = FieldType.INT32) List<Integer> values
            ) implements Message {}
            """;

    // ============================================================ Compile harness

    private static final String SERVICES = "META-INF/services/io.vidocq.jakartaee.champollion.protobuf.ParserProvider";

    record CompileResult(Path sourcesOutput, Path classesOutput) {}

    static CompileResult compile(Path tmp, Map<String, String> sources) throws Exception {
        Attempt attempt = attempt(tmp, sources);
        if (!attempt.ok()) {
            StringBuilder sb = new StringBuilder("Compilation failed:\n").append(attempt.diagnostics());
            try (Stream<Path> walk = Files.walk(attempt.result().sourcesOutput())) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    sb.append("\n--- ").append(attempt.result().sourcesOutput().relativize(p)).append(" ---\n")
                            .append(Files.readString(p));
                }
            }
            fail(sb.toString());
        }
        return attempt.result();
    }

    record Attempt(boolean ok, String diagnostics, CompileResult result) {}

    @SuppressWarnings("StringSplitter") // path entries: a trailing empty one is no entry, and blanks are skipped below
    private static Attempt attempt(Path tmp, Map<String, String> sources) throws Exception {
        Path src = tmp.resolve("src");
        Path classes = tmp.resolve("classes");
        Path gen = tmp.resolve("sources-gen");
        Files.createDirectories(src);
        Files.createDirectories(classes);
        Files.createDirectories(gen);

        // Écrit les sources d'entrée sur disque
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path file = src.resolve(e.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, e.getValue());
            units.add(new InMemorySource(e.getKey(), e.getValue()));
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) fail("No JDK compiler available");

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, null);
        fm.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(classes));
        fm.setLocationFromPaths(StandardLocation.SOURCE_OUTPUT, List.of(gen));
        // The class output is on the class path, as in an IDE's incremental build.
        List<Path> classPath = new ArrayList<>(List.of(classes));
        for (String entry : System.getProperty("java.class.path", "").split(java.io.File.pathSeparator)) {
            if (!entry.isBlank()) classPath.add(Path.of(entry));
        }
        fm.setLocationFromPaths(StandardLocation.CLASS_PATH, classPath);

        List<String> opts = List.of(
                "--add-modules", "io.vidocq.jakartaee.champollion.protobuf",
                "--module-path", System.getProperty("jdk.module.path", ""));

        JavaCompiler.CompilationTask task = compiler.getTask(null, fm, diagnostics, opts, null, units);
        task.setProcessors(List.of(new ProtobufStaticProcessor()));
        boolean ok = task.call();
        StringBuilder sb = new StringBuilder();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            sb.append("  ").append(d.getKind()).append(": ")
                    .append(d.getMessage(null)).append('\n');
        }
        return new Attempt(ok, sb.toString(), new CompileResult(gen, classes));
    }

    static final class InMemorySource extends SimpleJavaFileObject {
        private final String code;
        InMemorySource(String fqn, String code) {
            super(URI.create("string:///" + fqn.replace('.', '/') + ".java"), Kind.SOURCE);
            this.code = code;
        }
        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return code; }
    }
}
