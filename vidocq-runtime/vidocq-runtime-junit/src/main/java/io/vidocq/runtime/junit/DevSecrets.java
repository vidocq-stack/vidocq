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
package io.vidocq.runtime.junit;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;

/**
 * The secrets of the dev services of a {@code vidocq:dev} or {@code vidocq:test} run: their passwords, and the URLs
 * that hold credentials. The run's Maven gets the path of the file that holds them in {@value #FILE_PROPERTY}, never
 * their values, which a command line shows any local user, and Surefire's copies of the properties of its forked JVM
 * any other account may read (BUG-20261219-42). The session listener reads the file before the first test.
 *
 * <p>The plugin that wrote the file deletes it once the run ended: the forked JVMs of one run, when Surefire starts
 * several, each read it.</p>
 */
final class DevSecrets {

    /** Copy of {@code io.vidocq.runtime.maven.dev.SecretsRoute.FILE_PROPERTY}: this module does not depend on it. */
    static final String FILE_PROPERTY = "vidocq.dev.secrets-file";

    private DevSecrets() {}

    /**
     * Sets in {@code system} each property of the file {@code system} names in {@value #FILE_PROPERTY} that it does
     * not hold yet: a value the test JVM got otherwise, from the project's Surefire configuration for one, wins, as it
     * did over a {@code -D} of the run's Maven. Nothing when no file is named; a file that cannot be read is reported
     * as a warning, and the tests run without its secrets.
     */
    static void load(Properties system) {
        String name = system.getProperty(FILE_PROPERTY);
        if (name == null || name.isBlank()) {
            return;
        }
        Properties secrets = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(name))) {
            secrets.load(in);
        } catch (IOException | RuntimeException e) {
            System.getLogger(DevSecrets.class.getName()).log(System.Logger.Level.WARNING,
                    "The dev services'' secrets of this test run cannot be read from {0}: {1}", name, e.toString());
            return;
        }
        secrets.stringPropertyNames().forEach(key -> {
            if (system.getProperty(key) == null) {
                system.setProperty(key, secrets.getProperty(key));
            }
        });
        closeReports(Path.of(system.getProperty("basedir", system.getProperty("user.dir", "."))));
    }

    /**
     * Makes {@code <basedir>/target/surefire-reports} {@code rwx------} where the file system has POSIX permissions:
     * Surefire copies every system property of the test JVM, these secrets among them, into each {@code TEST-*.xml},
     * created with the default permissions of new files (BUG-20261219-54). The plugin closes it before the run too;
     * this covers a run the plugin did not start. Nothing elsewhere, nor when the permissions cannot be changed.
     */
    private static void closeReports(Path basedir) {
        Path reports = basedir.resolve("target").resolve("surefire-reports");
        closeReports(reports, Files.getFileAttributeView(reports, PosixFileAttributeView.class));
    }

    /** {@link #closeReports(Path)} through {@code view}, the POSIX view of {@code reports}, or {@code null}. */
    static void closeReports(Path reports, PosixFileAttributeView view) {
        try {
            if (view != null && Files.isDirectory(reports)) {
                view.setPermissions(PosixFilePermissions.fromString("rwx------"));
            }
        } catch (IOException _) {
            // the reports keep their permissions
        }
    }
}
