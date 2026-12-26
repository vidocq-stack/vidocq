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
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Reads the files of a project for the migration analysis (Vidocq/vidocq#1402), once, whatever source the analysis is
 * for: the poms, the Java sources of {@code src/main/java} and {@code src/test/java}, the configuration files, and
 * the path of every other file, which the file rules match.
 *
 * <p>It only reads. It never follows a symbolic link, never leaves the project, skips {@code target},
 * {@code build}, {@code node_modules} and {@code .git}, reads no file above {@link #MAX_FILE_SIZE} bytes and none that
 * is not UTF-8 text, and stops after {@link #MAX_FILES} files. Whatever it does not read is a note.</p>
 */
final class MigrationScan {

    /** The size above which a file is not read. */
    static final long MAX_FILE_SIZE = 2L << 20;
    /** The number of files after which the walk stops. */
    static final int MAX_FILES = 200_000;

    private static final Set<String> SKIPPED_FOLDERS = Set.of("target", "build", "node_modules", ".git");
    private static final Set<String> GRADLE_FILES = Set.of("build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts");

    /** A pom, as {@link PomCoordinates} read it. */
    record Pom(String file, PomCoordinates.Result result) {}

    /** A Java source, as {@link JavaUses} read it. */
    record Source(String file, JavaUses.Result uses) {}

    /** A configuration file: its keys, and the lines where a YAML file starts a document after the first. */
    record Config(String file, List<PropertyKeys.Key> keys, List<Integer> documentLines) {}

    private final List<Pom> poms = new ArrayList<>();
    private final List<Source> sources = new ArrayList<>();
    private final List<Config> configs = new ArrayList<>();
    private final List<String> files = new ArrayList<>();
    private final List<MigrationReport.Note> notes = new ArrayList<>();
    private int filesRead;
    private int filesSkipped;

    private MigrationScan() {}

    List<Pom> poms() {
        return poms;
    }

    List<Source> sources() {
        return sources;
    }

    List<Config> configs() {
        return configs;
    }

    /** The path of every regular file seen, relative to the project, with forward slashes. */
    List<String> files() {
        return files;
    }

    List<MigrationReport.Note> notes() {
        return notes;
    }

    int filesRead() {
        return filesRead;
    }

    int filesSkipped() {
        return filesSkipped;
    }

    /**
     * Reads the project in {@code directory}, which must be a directory; a link to one is resolved first, as the
     * caller chose it.
     *
     * @throws IllegalArgumentException when {@code directory} is not a directory
     */
    static MigrationScan read(Path directory) {
        Path root;
        try {
            root = directory.toRealPath();
        } catch (IOException e) {
            throw new IllegalArgumentException("not a directory: " + directory, e);
        }
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("not a directory: " + directory);
        }
        MigrationScan scan = new MigrationScan();
        try {
            Files.walkFileTree(root, new Walker(root, scan));
        } catch (IOException e) {
            scan.note(".", 0, "cannot be read: " + e.getMessage());
        }
        return scan;
    }

    private void note(String file, int line, String message) {
        notes.add(new MigrationReport.Note(file, line, message));
    }

    private void skipped(String file, String message) {
        filesSkipped++;
        note(file, 0, message);
    }

    private void visit(String relative, String name, long size, Path file) {
        files.add(relative);
        if (GRADLE_FILES.contains(name)) {
            note(relative, 0, "unsupported file: a Gradle build is not read, only Maven poms");
            return;
        }
        boolean pom = name.equals("pom.xml");
        boolean java = name.endsWith(".java") && inJavaFolder("/" + relative);
        boolean properties = isProperties(name);
        boolean yaml = isYaml(name);
        if (!pom && !java && !properties && !yaml) {
            return;
        }
        String text = read(relative, size, file);
        if (text == null) {
            return;
        }
        filesRead++;
        if (pom) {
            poms.add(new Pom(relative, PomCoordinates.read(text)));
        } else if (java) {
            sources.add(new Source(relative, JavaUses.scan(text)));
        } else if (properties) {
            configs.add(new Config(relative, PropertyKeys.read(text), List.of()));
        } else {
            readYaml(relative, text);
        }
    }

    private void readYaml(String relative, String text) {
        YamlKeys.Result yaml = YamlKeys.read(text);
        for (YamlKeys.Problem problem : yaml.problems()) {
            note(relative, problem.line(), problem.reason());
        }
        configs.add(new Config(relative, yaml.keys().stream().map(k -> new PropertyKeys.Key(k.line(), k.path()))
                .toList(), yaml.documentLines()));
    }

    private static boolean inJavaFolder(String path) {
        return path.contains("/src/main/java/") || path.contains("/src/test/java/");
    }

    private static boolean isProperties(String name) {
        return name.equals("application.properties") || name.equals("microprofile-config.properties")
                || (name.startsWith("application-") && name.endsWith(".properties"));
    }

    private static boolean isYaml(String name) {
        return name.equals("application.yml") || name.equals("application.yaml")
                || (name.startsWith("application-") && (name.endsWith(".yml") || name.endsWith(".yaml")));
    }

    /** The text of a file, or {@code null} with a note saying why it was not read. */
    private String read(String relative, long size, Path file) {
        if (size > MAX_FILE_SIZE) {
            skipped(relative, "skipped: too large (" + size + " bytes, the limit is " + MAX_FILE_SIZE + ")");
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException _) {
            skipped(relative, "skipped: not valid UTF-8 text");
        } catch (IOException e) {
            skipped(relative, "skipped: cannot be read (" + e.getClass().getSimpleName() + ")");
        }
        return null;
    }

    /** The walk: it skips the folders no project's own file is in, and every link. */
    private static final class Walker extends SimpleFileVisitor<Path> {
        private final Path root;
        private final MigrationScan scan;

        Walker(Path root, MigrationScan scan) {
            this.root = root;
            this.scan = scan;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            if (!dir.equals(root) && SKIPPED_FOLDERS.contains(dir.getFileName().toString())) {
                return FileVisitResult.SKIP_SUBTREE;
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            String relative = relative(file);
            if (attrs.isSymbolicLink()) {
                scan.skipped(relative, "skipped: symbolic link, not followed");
            } else if (attrs.isRegularFile()) {
                if (scan.files.size() >= MAX_FILES) {
                    scan.note(".", 0, "stopped: the project holds more than " + MAX_FILES + " files");
                    return FileVisitResult.TERMINATE;
                }
                scan.visit(relative, file.getFileName().toString(), attrs.size(), file);
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exc) {
            scan.skipped(relative(file), "skipped: cannot be read (" + exc.getClass().getSimpleName() + ")");
            return FileVisitResult.CONTINUE;
        }

        private String relative(Path file) {
            StringJoiner joiner = new StringJoiner("/");
            root.relativize(file).forEach(part -> joiner.add(part.toString()));
            return joiner.toString();
        }
    }
}
