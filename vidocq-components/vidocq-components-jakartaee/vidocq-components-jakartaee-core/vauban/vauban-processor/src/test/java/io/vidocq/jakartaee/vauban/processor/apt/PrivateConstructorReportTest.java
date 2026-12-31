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
package io.vidocq.jakartaee.vauban.processor.apt;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The beans the container builds through a private constructor, by reflection, are reported at build, at the level
 * {@code -Avauban.privateConstructors=allow|warn|error} chooses (vauban#694). The default, {@code allow}, says it in one
 * note per module.
 */
@DisplayName("Beans built through a private constructor: -Avauban.privateConstructors")
class PrivateConstructorReportTest {

    private static final String REPORTED = "built by reflection through a private constructor";

    /** Two beans with a private constructor, and the shapes that must stay out of the report. */
    private static final Map<String, String> SOURCES = Map.of(
            "app/Hidden.java", """
                    package app;

                    @jakarta.enterprise.context.Dependent
                    public class Hidden {
                        private Hidden() {
                        }
                    }
                    """,
            "app/Injected.java", """
                    package app;

                    @jakarta.enterprise.context.Dependent
                    public class Injected {
                        @jakarta.inject.Inject
                        private Injected(Hidden hidden) {
                        }
                    }
                    """,
            "app/Visible.java", """
                    package app;

                    @jakarta.enterprise.context.Dependent
                    public class Visible {
                        Visible() {
                        }
                    }
                    """,
            "app/WithInject.java", """
                    package app;

                    @jakarta.enterprise.context.Dependent
                    public class WithInject {
                        private WithInject() {
                        }

                        @jakarta.inject.Inject
                        WithInject(Hidden hidden) {
                        }
                    }
                    """,
            "app/Plain.java", """
                    package app;

                    @jakarta.enterprise.context.Dependent
                    public class Plain {
                    }
                    """,
            "app/Base.java", """
                    package app;

                    @jakarta.enterprise.context.Dependent
                    public abstract class Base {
                        private Base() {
                        }
                    }
                    """);

    private static List<String> reports(ProcessorCompiler.Result result) {
        return result.messages().stream().filter(message -> message.contains(REPORTED)).toList();
    }

    private static List<String> aboutBeans(ProcessorCompiler.Result result) {
        return result.messages().stream().filter(message -> message.contains("app.Hidden")
                || message.contains("app.Injected")).toList();
    }

    @Test
    @DisplayName("by default, one note names every bean and the cure")
    void defaultIsOneNote(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, SOURCES);

        assertTrue(result.success(), result.messages().toString());
        var reports = reports(result);
        assertEquals(1, reports.size(), result.messages().toString());
        var note = reports.getFirst();
        assertTrue(note.startsWith("NOTE: [Vauban] 2 beans are built by reflection through a private constructor: "
                + "app.Hidden, app.Injected"), note);
        assertTrue(note.contains("package-private"), note);
        assertTrue(note.contains("@Inject"), note);
        assertTrue(note.contains("-Avauban.privateConstructors"), note);
        assertFalse(note.contains("app.Visible") || note.contains("app.WithInject") || note.contains("app.Plain")
                || note.contains("app.Base"), note);
    }

    @Test
    @DisplayName("allow says the same as the default")
    void allowIsTheDefault(@TempDir Path dir, @TempDir Path other) throws IOException {
        var byDefault = ProcessorCompiler.compile(dir, SOURCES);
        var allow = ProcessorCompiler.compile(other, SOURCES, List.of("-Avauban.privateConstructors=allow"));

        assertTrue(allow.success(), allow.messages().toString());
        assertEquals(reports(byDefault), reports(allow));
    }

    @Test
    @DisplayName("a single bean is told in the singular")
    void oneBean(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, Map.of("app/Hidden.java", SOURCES.get("app/Hidden.java")));

        assertTrue(result.success(), result.messages().toString());
        assertTrue(reports(result).getFirst().startsWith(
                "NOTE: [Vauban] 1 bean is built by reflection through a private constructor: app.Hidden"),
                result.messages().toString());
    }

    @Test
    @DisplayName("a module with no such bean has nothing to report")
    void nothingToReport(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, Map.of("app/Plain.java", SOURCES.get("app/Plain.java"),
                "app/Visible.java", SOURCES.get("app/Visible.java")));

        assertTrue(result.success(), result.messages().toString());
        assertEquals(List.of(), reports(result));
    }

    @Test
    @DisplayName("warn reports each bean in a warning of its own, and no note")
    void warnOneByBean(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, SOURCES, List.of("-Avauban.privateConstructors=warn"));

        assertTrue(result.success(), result.messages().toString());
        var reports = aboutBeans(result).stream().filter(message -> message.contains("private constructor")).toList();
        assertEquals(2, reports.size(), result.messages().toString());
        assertTrue(reports.stream().allMatch(message -> message.startsWith("WARNING: ")), reports.toString());
        assertTrue(reports.stream().anyMatch(message -> message.contains("app.Hidden")), reports.toString());
        assertTrue(reports.stream().anyMatch(message -> message.contains("app.Injected")), reports.toString());
        assertTrue(reports.stream().allMatch(message -> message.contains("package-private")
                && message.contains("@Inject")), reports.toString());
        assertTrue(result.messages().stream().noneMatch(
                message -> message.startsWith("NOTE: ") && message.contains(REPORTED)), result.messages().toString());
    }

    @Test
    @DisplayName("error stops the build, with an error for each bean")
    void errorOneByBean(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, SOURCES, List.of("-Avauban.privateConstructors=error"));

        assertFalse(result.success(), result.messages().toString());
        var errors = result.messages().stream().filter(message -> message.startsWith("ERROR: ")
                && message.contains("private constructor")).toList();
        assertEquals(2, errors.size(), result.messages().toString());
        assertTrue(errors.stream().anyMatch(message -> message.contains("app.Hidden")), errors.toString());
        assertTrue(errors.stream().anyMatch(message -> message.contains("app.Injected")), errors.toString());
    }

    @Test
    @DisplayName("error lets a module with no such bean build")
    void errorWithNothingToReport(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, Map.of("app/Visible.java", SOURCES.get("app/Visible.java")),
                List.of("-Avauban.privateConstructors=error"));

        assertTrue(result.success(), result.messages().toString());
    }

    @Test
    @DisplayName("a private nested class is reported under its source name")
    void nestedClass(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, Map.of("app/Holder.java", """
                package app;

                public final class Holder {
                    @jakarta.enterprise.context.Dependent
                    private static class Inner {
                    }
                }
                """));

        assertTrue(result.success(), result.messages().toString());
        assertTrue(reports(result).getFirst().contains("app.Holder.Inner"), result.messages().toString());
    }

    @Test
    @DisplayName("a value that does not exist stops the build and lists the three")
    void unknownValue(@TempDir Path dir) throws IOException {
        var result = ProcessorCompiler.compile(dir, SOURCES, List.of("-Avauban.privateConstructors=refuse"));

        assertFalse(result.success(), result.messages().toString());
        assertTrue(result.mentions("vauban.privateConstructors must be allow, warn or error, not refuse"),
                result.messages().toString());
    }
}
