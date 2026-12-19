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
package io.vidocq.runtime.maven.dev;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The files that carry what must not go on a command line (BUG-20261219-42). */
class OwnerOnlyFileTest {

    /** A file its content cannot fill is deleted: no part of a secret stays behind. */
    @Test
    void aFileThatCannotBeFilledIsDeleted(@TempDir Path dir) throws IOException {
        var e = assertThrows(IOException.class, () -> OwnerOnlyFile.write(dir, "s-", ".properties", file -> {
            Files.writeString(file, "vidocq.pool.password=s3");
            throw new IOException("disk full");
        }));

        assertEquals("disk full", e.getMessage());
        try (var files = Files.list(dir)) {
            assertEquals(List.of(), files.toList());
        }
    }

    /** A file that cannot be deleted, a directory that is not empty for one, stays: nothing fails. */
    @Test
    void aFileThatCannotBeDeletedStays(@TempDir Path dir) throws IOException {
        Path full = Files.createDirectories(dir.resolve("full"));
        Files.writeString(full.resolve("child"), "x");

        OwnerOnlyFile.delete(full);
        OwnerOnlyFile.delete(null);

        assertTrue(Files.exists(full));
    }

    /** The properties file reads back as written, non-ASCII included, and only its owner reads it. */
    @Test
    void aPropertiesFileIsForItsOwnerAlone(@TempDir Path dir) throws IOException {
        Path file = OwnerOnlyFile.properties(dir.resolve("target"), Map.of("vidocq.pool.password", "pässword"));

        Properties read = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            read.load(in);
        }
        assertEquals("pässword", read.getProperty("vidocq.pool.password"));
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX permissions");
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
    }
}
