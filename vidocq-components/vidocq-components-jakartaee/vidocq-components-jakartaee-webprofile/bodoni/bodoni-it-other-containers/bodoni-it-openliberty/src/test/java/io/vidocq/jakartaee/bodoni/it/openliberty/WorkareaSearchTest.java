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
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The workarea search of {@link OpenLibertyPortabilityIT} runs while Liberty creates and renames OSGi
 * temporary files in the same tree (BOD-012): a file that vanishes between the listing of its directory
 * and the reading of its attributes is skipped, any other failure still fails the search.
 */
class WorkareaSearchTest {

    private static final Path VANISHED = Path.of("workarea", "org.eclipse.osgi", "framework.info5.tmp");

    @Test
    void aFileRemovedDuringTheWalkIsSkipped() throws IOException {
        WorkareaSearch.Collector collector = new WorkareaSearch.Collector("_fn.java");

        FileVisitResult result = collector.visitFileFailed(VANISHED, new NoSuchFileException(VANISHED.toString()));

        assertEquals(FileVisitResult.CONTINUE, result);
        assertEquals(List.of(), collector.found());
    }

    @Test
    void anyOtherFailureOnAFileFailsTheSearch() {
        WorkareaSearch.Collector collector = new WorkareaSearch.Collector("_fn.java");
        IOException denied = new AccessDeniedException(VANISHED.toString());

        IOException thrown = assertThrows(IOException.class, () -> collector.visitFileFailed(VANISHED, denied));

        assertSame(denied, thrown);
    }

    @Test
    void aDirectoryRemovedDuringItsListingIsSkipped() throws IOException {
        WorkareaSearch.Collector collector = new WorkareaSearch.Collector("_fn.java");
        Path directory = VANISHED.getParent();

        FileVisitResult result = collector.postVisitDirectory(directory, new NoSuchFileException(directory.toString()));

        assertEquals(FileVisitResult.CONTINUE, result);
    }

    @Test
    void anyOtherFailureOnADirectoryFailsTheSearch() {
        WorkareaSearch.Collector collector = new WorkareaSearch.Collector("_fn.java");
        Path directory = VANISHED.getParent();
        IOException denied = new AccessDeniedException(directory.toString());

        IOException thrown = assertThrows(IOException.class, () -> collector.postVisitDirectory(directory, denied));

        assertSame(denied, thrown);
    }

    @Test
    void theSearchFindsTheFileOfThatNameOnly(@TempDir Path root) throws IOException {
        Path pages = Files.createDirectories(root.resolve("org.eclipse.osgi/42/data/jsp"));
        Path expected = Files.writeString(pages.resolve("_fn.java"), "class _fn {}");
        Files.writeString(pages.resolve("_fn.class"), "");
        Files.writeString(pages.resolve("_core.java"), "class _core {}");
        Files.writeString(root.resolve("org.eclipse.osgi/framework.info5"), "");

        assertEquals(List.of(expected), WorkareaSearch.find(root, "_fn.java"));
    }
}
