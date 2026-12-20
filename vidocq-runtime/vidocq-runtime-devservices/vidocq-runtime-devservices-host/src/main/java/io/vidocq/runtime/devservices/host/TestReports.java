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
package io.vidocq.runtime.devservices.host;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * The directory of a project's Surefire reports, closed to the other accounts of the machine when the test JVM holds
 * a dev service's secret (BUG-20261219-54). Surefire copies every system property of the test JVM into the
 * {@code <properties>} element of each {@code TEST-*.xml}, the secrets the dev services set there among them, and
 * creates the reports with the default permissions of new files, which the other accounts usually read.
 *
 * <p>Only Surefire's default directory is known: a {@code reportsDirectory} configured elsewhere, and Failsafe's
 * {@code failsafe-reports}, are left as they are.</p>
 */
public final class TestReports {

    private TestReports() {}

    /** {@code <basedir>/target/surefire-reports}, where Surefire writes the reports of the project by default. */
    public static Path of(Path basedir) {
        return basedir.resolve("target").resolve("surefire-reports");
    }

    /**
     * Makes {@code dir} {@code rwx------}, when it is a directory of a file system with POSIX permissions: the reports
     * in it keep their own permissions, but no other account can open them. Nothing on another file system, nor when
     * the permissions cannot be changed, a directory of another account for one.
     *
     * @return whether {@code dir} is now closed to the other accounts
     */
    public static boolean restrict(Path dir) {
        return restrict(dir, Files.getFileAttributeView(dir, PosixFileAttributeView.class));
    }

    /** {@link #restrict(Path)} through {@code view}, the POSIX view of {@code dir}, or {@code null}. */
    static boolean restrict(Path dir, PosixFileAttributeView view) {
        if (view == null || !Files.isDirectory(dir)) {
            return false;
        }
        try {
            view.setPermissions(PosixFilePermissions.fromString("rwx------"));
            return true;
        } catch (IOException _) {
            return false;
        }
    }
}
