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
package io.vidocq.jakartaee.bodoni.it.openliberty;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds files by name under the workarea of a running Open Liberty server (BOD-012). Liberty creates and
 * renames OSGi temporary files there meanwhile ({@code org.eclipse.osgi/framework.info5.tmp}): a file or
 * directory that vanishes during the walk is skipped, where {@link Files#walk(Path, java.nio.file.FileVisitOption...)}
 * fails the whole search with an {@link java.io.UncheckedIOException}. Any other failure still fails it.
 */
final class WorkareaSearch {

    private WorkareaSearch() {
    }

    /** The regular files named {@code fileName} under {@code root}, in walk order. */
    static List<Path> find(Path root, String fileName) throws IOException {
        Collector collector = new Collector(fileName);
        Files.walkFileTree(root, collector);
        return collector.found();
    }

    /** The visitor of {@link #find}: collects the matches and skips what Liberty removed meanwhile. */
    static final class Collector extends SimpleFileVisitor<Path> {

        private final String fileName;
        private final List<Path> found = new ArrayList<>();

        Collector(String fileName) {
            this.fileName = fileName;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            if (attributes.isRegularFile() && file.getFileName().toString().equals(fileName)) {
                found.add(file);
            }
            return FileVisitResult.CONTINUE;
        }

        /** A file, or a directory before it is opened, that vanished after its parent was listed. */
        @Override
        public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
            if (failure instanceof NoSuchFileException) {
                return FileVisitResult.CONTINUE;
            }
            throw failure;
        }

        /** A directory that vanished while it was being listed. */
        @Override
        public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
            if (failure == null || failure instanceof NoSuchFileException) {
                return FileVisitResult.CONTINUE;
            }
            throw failure;
        }

        List<Path> found() {
            return List.copyOf(found);
        }
    }
}
