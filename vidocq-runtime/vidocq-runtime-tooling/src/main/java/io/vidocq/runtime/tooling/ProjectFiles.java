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
 */
package io.vidocq.runtime.tooling;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Reads and writes the files of a project (its pom, {@code module-info.java}, {@code vidocq.properties}) without ever
 * leaving it: a file that is a symbolic link, or that sits below a folder linked outside the project, is refused.
 * A project comes from anywhere; the file a link points to belongs to someone else.
 */
public final class ProjectFiles {

    private ProjectFiles() {}

    /**
     * Checks that {@code file} is a plain file of the project in {@code projectDir}, existing or not.
     *
     * @throws IOException when {@code file} is a link, or resolves outside the project
     */
    public static void requireInside(Path projectDir, Path file) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        String label = String.valueOf(normalized.getFileName());
        if (Files.isSymbolicLink(normalized)) {
            throw new IOException(label + " is a symbolic link: not followed");
        }
        Path root = projectDir.toRealPath();
        Path existing = nearestExisting(normalized);
        if (existing == null || !existing.toRealPath().startsWith(root)) {
            throw new IOException(label + " is not inside the project: not touched");
        }
    }

    /** {@code path}, or the closest parent that exists; {@code null} when none does. */
    private static Path nearestExisting(Path path) {
        for (Path p = path; p != null; p = p.getParent()) {
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                return p;
            }
        }
        return null;
    }

    /** Writes {@code content} to {@code file} after {@link #requireInside}, creating its folders; links are not followed. */
    public static void write(Path projectDir, Path file, String content) throws IOException {
        requireInside(projectDir, file);
        Files.createDirectories(file.getParent());
        requireInside(projectDir, file);
        Files.writeString(file, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }
}
