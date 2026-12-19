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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * The files that hand a process the values that must not go on its command line, which any local user reads with
 * {@code ps}: a dev service's password, or a system property of the build (BUG-20261219-42). Each is created
 * {@code rw-------} where the file system has POSIX permissions, so that no other account reads it; elsewhere (Windows)
 * the permissions the directory gives a new file apply. Its creator deletes it once the process ended: a creator
 * killed outright ({@code SIGKILL}) leaves it where it is, still {@code rw-------}.
 */
final class OwnerOnlyFile {

    private static final FileAttribute<?>[] OWNER_ONLY =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
                    ? new FileAttribute<?>[] {
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))}
                    : new FileAttribute<?>[0];

    private OwnerOnlyFile() {}

    /**
     * A Java argument file holding {@code options}, one per line, in the temporary directory: the {@code java}
     * launcher reads it in place of {@code @<file>}. Each option is quoted, so that its blanks, quotes, backslashes
     * and {@code #} stay as they are.
     */
    static Path argFile(List<String> options) throws IOException {
        String text = options.stream().map(OwnerOnlyFile::quote).collect(Collectors.joining("\n", "", "\n"));
        // The launcher reads the file in the platform's encoding, as it reads its command line.
        byte[] bytes = text.getBytes(Charset.forName(System.getProperty("native.encoding"), StandardCharsets.UTF_8));
        return write(null, "vidocq-child-", ".args", file -> Files.write(file, bytes));
    }

    /**
     * A properties file holding {@code properties}, in {@code dir}, as {@link Properties#load(java.io.InputStream)}
     * reads it: the file of secrets a test run names ({@link SecretsRoute}).
     */
    static Path properties(Path dir, Map<String, String> properties) throws IOException {
        Properties file = new Properties();
        file.putAll(properties);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        file.store(bytes, null);
        return write(dir, "vidocq-dev-tests-", ".properties", out -> Files.write(out, bytes.toByteArray()));
    }

    /** Deletes {@code file}, when there is one; a file that cannot be deleted stays where only its owner reads it. */
    static void delete(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException _) {
            // readable by its owner alone
        }
    }

    /** {@code option} between double quotes, as the {@code java} launcher reads an argument file. */
    private static String quote(String option) {
        return '"' + option.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")
                + '"';
    }

    /** Writes the content of a file just created. */
    @FunctionalInterface
    interface Content {
        void writeTo(Path file) throws IOException;
    }

    /**
     * A new file of {@code dir}, or of the temporary directory when {@code dir} is {@code null}, that {@code content}
     * fills; deleted when it cannot, so that no part of a secret stays behind.
     */
    static Path write(Path dir, String prefix, String suffix, Content content) throws IOException {
        Path file = dir == null
                ? Files.createTempFile(prefix, suffix, OWNER_ONLY)
                : Files.createTempFile(Files.createDirectories(dir), prefix, suffix, OWNER_ONLY);
        try {
            content.writeTo(file);
        } catch (IOException | RuntimeException e) {
            delete(file);
            throw e;
        }
        return file;
    }
}
