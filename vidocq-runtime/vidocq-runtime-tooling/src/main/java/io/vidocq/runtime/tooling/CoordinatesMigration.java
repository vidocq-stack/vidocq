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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * An application on the names of Vidocq 0.5 (Vidocq/vidocq#1477): where it holds them, the check of
 * {@code vidocq doctor} that names their replacement, and the fix that moves them. Its build stops before any goal
 * runs ("version is missing": the BOM manages the new coordinates only), so the fix is the CLI's, and the files it
 * reads are on the disk: the pom, the Java sources of {@code src/main/java} and {@code src/test/java}
 * ({@code module-info.java} among them), and the {@code META-INF/services} files named after a brick's interface.
 */
final class CoordinatesMigration {

    static final String CHECK = "Coordinates";
    private static final String POM_XML = "pom.xml";
    /**
     * Read and written byte for byte: the names are ASCII, and a source in another encoding than UTF-8 keeps its
     * bytes (a test of the doctor writes one).
     */
    private static final Charset BYTES = StandardCharsets.ISO_8859_1;
    private static final List<String> SOURCE_ROOTS = List.of("src/main/java", "src/test/java");
    private static final List<String> SERVICE_DIRS = List.of("src/main/resources/META-INF/services",
            "src/test/resources/META-INF/services");

    private CoordinatesMigration() {}

    /** The names of 0.5 the project in {@code projectDir} holds, each with its new name; empty when none. */
    static Map<String, String> find(Path projectDir, String pom) {
        Map<String, String> renames = new LinkedHashMap<>(LegacyCoordinates.renames(pom));
        try {
            for (Path file : files(projectDir)) {
                renames.putAll(LegacyCoordinates.renames(Files.readString(file, BYTES)));
                renames.putAll(LegacyCoordinates.renames(file.getFileName().toString()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the sources of " + projectDir, e);
        }
        return renames;
    }

    /** The failure of a project that holds the names of 0.5, {@code renames}; {@code --fix} repairs it. */
    static Diagnostic diagnostic(Map<String, String> renames) {
        String names = renames.entrySet().stream().map(e -> e.getKey() + " → " + e.getValue())
                .collect(Collectors.joining(", "));
        return Diagnostic.fail(CHECK, "names of Vidocq 0.5: " + names,
                "After 0.5, Vidocq moved the bricks to the family of their specification, merged the core and web"
                        + " Jakarta EE extensions and took the word module out of the coordinates of the repackaged H2"
                        + " jar; the BOM manages only the new names, so Maven stops on \"version is"
                        + " missing\" before any goal runs. Run vidocq doctor --fix: it moves the pom, module-info.java,"
                        + " the sources and the service files. The configuration keys keep their names.")
                .asFixable();
    }

    /**
     * Moves the names of 0.5 in the project in {@code projectDir}: the pom, the Java sources, and the service files,
     * renamed when their name holds one.
     *
     * @return whether it changed a file
     */
    static boolean fix(Path projectDir, Reporter reporter) throws IOException {
        long lines = 0;
        List<String> rewritten = new ArrayList<>();
        List<String> renamed = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        files.add(projectDir.resolve(POM_XML));
        files.addAll(files(projectDir));
        for (Path file : files) {
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String text = Files.readString(file, BYTES);
            String moved = LegacyCoordinates.rewrite(text);
            if (!moved.equals(text)) {
                Files.writeString(file, moved, BYTES);
                lines += changedLines(text, moved);
                rewritten.add(relative(projectDir, file));
            }
            String name = file.getFileName().toString();
            String newName = LegacyCoordinates.rewrite(name);
            if (!newName.equals(name)) {
                Files.move(file, file.resolveSibling(newName));
                renamed.add(relative(projectDir, file));
            }
        }
        if (rewritten.isEmpty() && renamed.isEmpty()) {
            return false;
        }
        List<String> parts = new ArrayList<>();
        if (!rewritten.isEmpty()) {
            parts.add(lines + " line(s) in " + rewritten.size() + " file(s): " + String.join(", ", rewritten));
        }
        if (!renamed.isEmpty()) {
            parts.add(renamed.size() + " file(s) renamed: " + String.join(", ", renamed));
        }
        reporter.success("Moved the names of Vidocq 0.5", String.join("; ", parts) + " (Vidocq/vidocq#1477)");
        return true;
    }

    /** The lines {@code moved} changed in {@code text}: a name of 0.5 holds no line break, so both have as many. */
    private static long changedLines(String text, String moved) {
        List<String> before = text.lines().toList();
        List<String> after = moved.lines().toList();
        long changed = 0;
        for (int i = 0; i < Math.min(before.size(), after.size()); i++) {
            if (!before.get(i).equals(after.get(i))) {
                changed++;
            }
        }
        return changed;
    }

    private static String relative(Path projectDir, Path file) {
        return projectDir.relativize(file).toString().replace('\\', '/');
    }

    /** The Java sources and the service files of the project, sorted. */
    private static List<Path> files(Path projectDir) throws IOException {
        List<Path> files = new ArrayList<>();
        for (String root : SOURCE_ROOTS) {
            files.addAll(list(projectDir.resolve(root), true));
        }
        for (String dir : SERVICE_DIRS) {
            files.addAll(list(projectDir.resolve(dir), false));
        }
        return files;
    }

    private static List<Path> list(Path dir, boolean javaOnly) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> walk = javaOnly ? Files.walk(dir) : Files.list(dir)) {
            return walk.filter(Files::isRegularFile)
                    .filter(f -> !javaOnly || f.getFileName().toString().endsWith(".java"))
                    .sorted().toList();
        }
    }
}
