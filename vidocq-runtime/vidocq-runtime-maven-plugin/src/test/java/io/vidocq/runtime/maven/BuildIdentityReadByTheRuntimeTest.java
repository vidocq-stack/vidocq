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
package io.vidocq.runtime.maven;

import io.vidocq.buildinfo.BuildIdentity;
import io.vidocq.buildinfo.GitCommitTime;
import io.vidocq.buildinfo.GitStatus;
import io.vidocq.runtime.core.banner.BuildInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Vidocq/vidocq#380: the build identity {@code vidocq:build-info} writes, with the classes of
 * {@code io.vidocq:vidocq-build-info-maven-plugin} (Vidocq/vidocq#713), is what the runtime's {@link BuildInfo} reads.
 */
class BuildIdentityReadByTheRuntimeTest {

    private static final String COMMIT = "9beafc47e1c8685e0123456789abcdef01234567";
    private static final Instant BUILT = Instant.parse("2026-11-07T10:00:00Z");
    private static final Instant COMMITTED = Instant.parse("2026-11-06T09:30:00Z");

    @TempDir
    Path dir;

    /** The file is the one the startup banner reads, in the archive of the application. */
    @Test
    void theFileIsWhatTheRuntimeReads() throws IOException {
        Path repo = repository(dir.resolve("repo"));
        Path classes = dir.resolve("classes");
        Path file = classes.resolve(BuildInfo.resource("todo"));
        Files.createDirectories(file.getParent());
        Files.writeString(file, BuildIdentity.collect(repo, "1.0.0-SNAPSHOT", BUILT, d -> Optional.of(false),
                (d, commit) -> Optional.of(COMMITTED)).properties());

        BuildInfo read = BuildInfo.read(null, null, classes.toUri());

        assertEquals("1.0.0-SNAPSHOT", read.version());
        assertEquals("9beafc47", read.commit());
        assertEquals(false, read.dirty());
        assertEquals(BUILT, read.builtAt());
        assertEquals(COMMITTED, read.committedAt());
    }

    @Test
    void anUnversionedFileReadsUnversionedInTheRuntime() throws IOException {
        Path classes = dir.resolve("classes");
        Path file = classes.resolve(BuildInfo.resource("todo"));
        Files.createDirectories(file.getParent());
        Files.writeString(file, BuildIdentity.collect(dir.resolve("plain"), "1.0.0-SNAPSHOT", BUILT, GitStatus.NONE,
                GitCommitTime.NONE).properties());

        BuildInfo read = BuildInfo.read(null, null, classes.toUri());

        assertEquals(BuildInfo.UNVERSIONED, read.commit());
        assertEquals(BUILT, read.builtAt());
        assertEquals(BuildIdentity.UNVERSIONED, BuildInfo.UNVERSIONED, "the plugin writes the word the runtime shows");
    }

    private static Path repository(Path root) throws IOException {
        write(root.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        write(root.resolve(".git/refs/heads/main"), COMMIT + "\n");
        return root;
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
