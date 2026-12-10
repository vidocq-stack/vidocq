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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The directory of a test layer: the roots of one module (the test output first, then the main output, as
 * {@code --patch-module} orders them) merged into one directory, since the Vauban layer maps a module to one archive.
 *
 * <p>The merge is copied again only when a root changed, as a stamp of every file of the roots says. A new merge is
 * written next to the target and moved onto it at once: a Surefire fork that merges into the same target at the same
 * time sees a whole directory, its own or the other's, never a half-copied one.
 */
final class TestLayerDirectory {

    /** The file of the merged directory that records what it was merged from. */
    static final String STAMP = ".vidocq-test-layer.stamp";

    private static final int ATTEMPTS = 10;

    private TestLayerDirectory() {}

    /**
     * Merges {@code roots} into {@code target}: a file of an earlier root wins over the same path in a later one, and a
     * root that does not exist (no test output yet) is skipped.
     *
     * @return {@code target}
     */
    static Path merge(List<Path> roots, Path target) throws IOException {
        var stamp = stamp(roots);
        if (stampOf(target).equals(stamp)) {
            return target;
        }
        var parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        var merged = Files.createDirectory(parent.resolve(sibling(target, "tmp")));
        try {
            copy(roots, merged);
            Files.writeString(merged.resolve(STAMP), stamp);
            install(merged, target, stamp);
        } finally {
            deleteTree(merged);
        }
        return target;
    }

    /** Moves {@code merged} onto {@code target}, unless another writer already put the same merge there. */
    private static void install(Path merged, Path target, String stamp) throws IOException {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            if (stampOf(target).equals(stamp)) {
                return;
            }
            if (Files.exists(target)) {
                // Renamed away at once, then deleted: a delete walking the target could empty a directory another
                // writer moves there meanwhile.
                var old = target.resolveSibling(sibling(target, "old"));
                try {
                    Files.move(target, old, StandardCopyOption.ATOMIC_MOVE);
                    deleteTree(old);
                } catch (NoSuchFileException _) {
                    // Another writer moved it away first.
                }
            }
            try {
                Files.move(merged, target, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (FileAlreadyExistsException | DirectoryNotEmptyException | AccessDeniedException _) {
                // Another writer moved its merge there first: keep it if it is the same merge, or try again.
            }
        }
        throw new IOException("Cannot install the test layer directory " + target + ": other writers kept"
                + " replacing it");
    }

    private static String sibling(Path target, String kind) {
        return target.getFileName() + "." + kind + "-" + ProcessHandle.current().pid() + "-" + System.nanoTime();
    }

    private static void copy(List<Path> roots, Path merged) throws IOException {
        for (var root : roots) {
            for (var file : files(root)) {
                var copy = merged.resolve(root.relativize(file).toString());
                if (Files.notExists(copy)) {
                    Files.createDirectories(copy.getParent());
                    Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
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

    private static String stampOf(Path target) throws IOException {
        try {
            return Files.readString(target.resolve(STAMP));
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
