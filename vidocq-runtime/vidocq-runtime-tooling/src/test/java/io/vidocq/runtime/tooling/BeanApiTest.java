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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261204-74: {@code vidocq create} without an extension wrote an empty {@code module-info.java}, so the first bean
 * did not compile, and {@code vidocq doctor --fix} found nothing to repair.
 */
class BeanApiTest {

    private static final String API = "io.vidocq.jakartaee.vauban.api";
    private static final Pattern MODULE = Pattern.compile("\\bmodule\\s+([\\w.]+)\\s*\\{");
    private static final Pattern TRANSITIVE = Pattern.compile("\\brequires\\s+transitive\\s+(?:static\\s+)?([\\w.]+)");
    private static final Set<String> SKIPPED = Set.of("target", "node_modules", ".git", "test");

    private static final String BEAN = """
            package com.acme.demo;

            import jakarta.enterprise.context.ApplicationScoped;

            @ApplicationScoped
            public class Greeter {
            }
            """;

    private static String create(Path dir, boolean main, String... extensions) throws IOException {
        ProjectScaffolder.scaffold(new ProjectSpec("demo", "com.acme", "com.acme.demo", Set.of(extensions), null, main),
                dir, "0.6.0", new RecordingReporter());
        return Files.readString(moduleInfo(dir));
    }

    private static Path moduleInfo(Path dir) {
        return dir.resolve("demo/src/main/java/module-info.java");
    }

    private static Diagnostic directives(Path dir) {
        return ProjectDoctor.check(ProjectDoctor.read(dir.resolve("demo"), _ -> true)).stream()
                .filter(d -> d.name().equals("Module directives")).findFirst().orElseThrow();
    }

    @Test
    void aProjectWithoutExtensionReadsTheApiOfItsBeans(@TempDir Path dir) throws IOException {
        assertEquals("""
                module com.acme.demo {
                    requires io.vidocq.jakartaee.vauban.api;
                }
                """, create(dir, false));
    }

    /** No extension of these gives the API: the application reads it next to them. */
    @ParameterizedTest
    @ValueSource(strings = {"config-ravel", "pages-ibarra"})
    void aProjectWhoseExtensionsDoNotGiveTheApiReadsItToo(String extension, @TempDir Path dir) throws IOException {
        String source = create(dir, false, extension);

        assertTrue(source.startsWith("module com.acme.demo {\n    requires io.vidocq.jakartaee.vauban.api;\n"), source);
    }

    @Test
    void aProjectThatReadsItAlreadyGetsNoLine(@TempDir Path dir) throws IOException {
        assertFalse(create(dir.resolve("main"), true).contains(API));
        assertFalse(create(dir.resolve("rest"), false, "rest-cassini").contains(API));
    }

    /** The project earlier versions created: the doctor fails on it, and its fix writes the line. */
    @ParameterizedTest
    @ValueSource(strings = {"", "    requires jakarta.cdi;\n",
        "    requires io.vidocq.runtime.extensions.microprofile.ravel;\n"})
    void aBeanInAModuleThatDoesNotReadTheApiFailsAndIsRepaired(String directives, @TempDir Path dir) throws IOException {
        create(dir, false);
        Files.writeString(moduleInfo(dir), "module com.acme.demo {\n" + directives + "}\n");
        assertEquals(Diagnostic.Status.OK, directives(dir).status(), "no bean yet");
        // A source in another encoding is read as well.
        Files.writeString(moduleInfo(dir).resolveSibling("com/acme/demo/Greeter.java"), "// d\u00e9but\n" + BEAN,
                StandardCharsets.ISO_8859_1);

        assertEquals(Diagnostic.Status.FAIL, directives(dir).status());
        assertTrue(directives(dir).detail().contains("requires " + API), directives(dir).detail());
        assertTrue(ProjectDoctor.fix(dir.resolve("demo"), "0.6.0", new RecordingReporter()));

        // The project declares no MicroProfile Config implementation, and the fix adds Ravel's (#925).
        String ravel = directives.contains("ravel") ? ""
                : "    requires io.vidocq.runtime.extensions.microprofile.ravel; // vidocq:config-ravel\n";
        assertEquals("module com.acme.demo {\n" + directives + ravel + "    requires io.vidocq.jakartaee.vauban.api; // vidocq:beans\n}\n",
                Files.readString(moduleInfo(dir)));
        assertEquals(Diagnostic.Status.OK, directives(dir).status());
    }

    /** A module that is not Vidocq's may re-export the API: the doctor says nothing it is not sure of. */
    @Test
    void aModuleThatMayReadTheApiThroughAnotherIsLeftAlone() {
        assertFalse(BeanApi.unread("module a {\n    requires com.acme.library;\n}\n"));
        assertFalse(BeanApi.unread("module a { requires static transitive io.vidocq.jakartaee.vauban.api; }"));
        assertTrue(BeanApi.unread("module a {\n    // requires io.vidocq.jakartaee.vauban.api;\n    requires java.sql;\n}\n"));
    }

    /** {@link BeanApi#GIVEN_BY}, from what the modules of the reactor re-export. */
    @Test
    void theExtensionsThatGiveTheApiAreTheOnesWhoseModulesReExportIt() throws IOException {
        Map<String, List<String>> reExported = reExported(Path.of("..", ".."));
        Set<String> giving = new TreeSet<>();
        for (RegistryEntry e : KnownExtensions.catalog()) {
            List<String> read = new ArrayList<>(KnownExtensions.moduleRequires(e.id()));
            read.add(KnownExtensions.moduleName(e.id()).orElseThrow());
            if (reach(read, reExported).contains(API)) {
                giving.add(e.id());
            }
        }

        assertEquals(giving, new TreeSet<>(BeanApi.GIVEN_BY));
    }

    private static Set<String> reach(Collection<String> from, Map<String, List<String>> reExported) {
        Set<String> reached = new HashSet<>();
        Deque<String> following = new ArrayDeque<>(from);
        while (!following.isEmpty()) {
            String module = following.pop();
            if (reached.add(module)) {
                following.addAll(reExported.getOrDefault(module, List.of()));
            }
        }
        return reached;
    }

    /** The modules each module of {@code root} re-exports, read from the {@code module-info.java} of its main sources. */
    private static Map<String, List<String>> reExported(Path root) throws IOException {
        Map<String, List<String>> modules = new HashMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return SKIPPED.contains(dir.getFileName().toString()) ? FileVisitResult.SKIP_SUBTREE
                        : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (file.endsWith("src/main/java/module-info.java")) {
                    String source = Files.readString(file).replaceAll("(?s)/\\*.*?\\*/|//[^\\n]*", "");
                    MODULE.matcher(source).results().findFirst().ifPresent(m -> modules.put(m.group(1),
                            TRANSITIVE.matcher(source).results().map(r -> r.group(1)).toList()));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return modules;
    }
}
