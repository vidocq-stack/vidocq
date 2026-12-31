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
package io.vidocq.runtime.core;

import io.vidocq.runtime.spi.resource.ResourceDefinition;
import io.vidocq.runtime.spi.resource.ResourceDefinitionFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The directory of a test layer: the roots of one module (the test output first, then the main output, as
 * {@code --patch-module} orders them) merged into one directory, since the Vauban layer maps a module to one archive.
 *
 * <p>Each merge has a directory of its own, named after a digest of the files it was merged from, and is never
 * replaced: unchanged roots give the same directory without a copy, changed roots a new one. A merge is written to a
 * temporary directory and moved into place at once, so a Surefire fork that merges at the same time sees a whole
 * directory, and a JVM whose layer reads a merge never sees it change under it. A merge that no run used for
 * {@link #STALE} is deleted, as far as the file system lets it.
 */
final class TestLayerDirectory {

    /** The file of a merge that records what it was merged from. */
    static final String STAMP_FILE = ".vidocq-test-layer.stamp";

    /** How long a merge nobody used is kept. */
    static final Duration STALE = Duration.ofHours(1);

    private static final String TEMPORARY_PREFIX = ".tmp-";

    /**
     * The services files, merged rather than shadowed: the test compilation writes its own, with only the providers of
     * the test sources (a test package without main beans has one), and the main providers must stay listed.
     */
    private static final String SERVICES = "META-INF/services/";

    /**
     * The resource definition files, merged rather than shadowed: the test compilation writes its own, and the main
     * definitions must stay. Each file is read with {@link ResourceDefinitionFile#read} and the definitions of every
     * root are written back with {@link ResourceDefinitionFile#write}; equal definitions count once, two different
     * ones of one name throw {@link IllegalStateException}.
     */
    private static final String RESOURCE_DEFINITIONS = "META-INF/vidocq/resource-definitions/";

    /**
     * The files both outputs may hold that are joined, not won by the test output: each lists what its own compilation
     * found, and is read line by line. The Foy class index of the test output alone hid the application's classes from
     * a {@code @HandlesTypes} initializer, such as cassini-servlet's (BUG-20261210-123); a data source a test class
     * declares hid those of the application.
     */
    private static final Set<String> JOINED = Set.of("META-INF/foy/class-index.list",
            "META-INF/vidocq/datasources.list", "META-INF/vidocq/jndi-links.properties");

    private TestLayerDirectory() {}

    /**
     * Merges {@code roots} into a directory of {@code merges}: a file of an earlier root wins over the same path in a
     * later one, except a services file ({@code META-INF/services}), which lists the providers of every root, the resource
     * definition files ({@code META-INF/vidocq/resource-definitions/}), which merge the definitions of every root, and the
     * lists of {@link #JOINED}, which join the lines of every root, the earlier root's first; a root that does not exist (no
     * test output yet) is skipped.
     *
     * @param merges the directory that holds the merges, one per content
     * @return the directory of the merge
     */
    static Path merge(List<Path> roots, Path merges) throws IOException {
        var stamp = stamp(roots);
        var merged = merges.resolve(digest(stamp));
        if (!stampOf(merged).equals(stamp)) {
            Files.createDirectories(merges);
            var temporary = Files.createTempDirectory(merges, TEMPORARY_PREFIX);
            try {
                copy(roots, temporary);
                Files.writeString(temporary.resolve(STAMP_FILE), stamp);
                moveInPlace(temporary, merged, stamp);
            } finally {
                deleteTree(temporary);
            }
        }
        Files.setLastModifiedTime(merged, FileTime.fromMillis(System.currentTimeMillis()));
        removeStale(merges, merged);
        return merged;
    }

    private static void moveInPlace(Path temporary, Path merged, String stamp) throws IOException {
        try {
            Files.move(temporary, merged, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Another writer moved the same merge there first: keep it.
            if (!stampOf(merged).equals(stamp)) {
                throw e;
            }
        }
    }

    /** Deletes the merges and temporary directories nobody touched for {@link #STALE}, except {@code kept}. */
    private static void removeStale(Path merges, Path kept) {
        var limit = System.currentTimeMillis() - STALE.toMillis();
        try (var children = Files.list(merges)) {
            for (var child : children.toList()) {
                if (!child.equals(kept) && Files.getLastModifiedTime(child).toMillis() < limit) {
                    deleteTree(child);
                }
            }
        } catch (IOException | UncheckedIOException _) {
            // Best effort: another JVM may be deleting it, or still hold one of its files open.
        }
    }

    private static String digest(String stamp) {
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(stamp.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from the JDK", e);
        }
    }

    private static void copy(List<Path> roots, Path merged) throws IOException {
        var services = new LinkedHashMap<Path, LinkedHashSet<String>>();
        var resourceDefinitions = new LinkedHashMap<Path, List<ResourceDefinition>>();
        for (var root : roots) {
            for (var file : files(root)) {
                var relative = root.relativize(file).toString().replace('\\', '/');
                var copy = merged.resolve(relative);
                if (relative.startsWith(SERVICES)) {
                    services.computeIfAbsent(copy, _ -> new LinkedHashSet<>()).addAll(providers(file));
                } else if (relative.startsWith(RESOURCE_DEFINITIONS)) {
                    resourceDefinitions.computeIfAbsent(copy, _ -> new ArrayList<>()).addAll(readDefinitions(file));
                } else if (Files.notExists(copy)) {
                    Files.createDirectories(copy.getParent());
                    Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES);
                } else if (JOINED.contains(relative)) {
                    join(copy, file);
                }
            }
        }
        for (var entry : services.entrySet()) {
            Files.createDirectories(entry.getKey().getParent());
            Files.writeString(entry.getKey(), String.join("\n", entry.getValue()) + "\n");
        }
        for (var entry : resourceDefinitions.entrySet()) {
            Files.createDirectories(entry.getKey().getParent());
            Files.writeString(entry.getKey(), ResourceDefinitionFile.write(entry.getValue()));
        }
    }

    /** The definitions of one file; a file the build did not write whole names itself. */
    private static List<ResourceDefinition> readDefinitions(Path file) throws IOException {
        try (var in = Files.newInputStream(file)) {
            return ResourceDefinitionFile.read(in);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Cannot read the resource definitions file " + file, e);
        }
    }

    /** The provider names a services file lists, without its comments and blank lines. */
    private static List<String> providers(Path servicesFile) throws IOException {
        var names = new ArrayList<String>();
        for (var line : Files.readAllLines(servicesFile, StandardCharsets.UTF_8)) {
            var comment = line.indexOf('#');
            var name = (comment < 0 ? line : line.substring(0, comment)).strip();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    /** Appends the lines of {@code later} to those of {@code earlier}, from a line of their own. */
    private static void join(Path earlier, Path later) throws IOException {
        var head = Files.readString(earlier, StandardCharsets.UTF_8);
        var separator = head.isEmpty() || head.endsWith("\n") ? "" : "\n";
        Files.writeString(earlier, separator + Files.readString(later, StandardCharsets.UTF_8), StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
    }

    /** One line per file of every root: its root's index, its relative path, its size and its last modification. */
    static String stamp(List<Path> roots) throws IOException {
        var lines = new ArrayList<String>();
        for (int i = 0; i < roots.size(); i++) {
            var root = roots.get(i);
            for (var file : files(root)) {
                lines.add(i + "\t" + root.relativize(file).toString().replace('\\', '/') + "\t" + Files.size(file)
                        + "\t" + Files.getLastModifiedTime(file).toMillis());
            }
        }
        lines.sort(Comparator.naturalOrder());
        return String.join("\n", lines) + "\n";
    }

    private static String stampOf(Path merged) throws IOException {
        try {
            return Files.readString(merged.resolve(STAMP_FILE));
        } catch (NoSuchFileException _) {
            return "";
        }
    }

    private static List<Path> files(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (Files.notExists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
