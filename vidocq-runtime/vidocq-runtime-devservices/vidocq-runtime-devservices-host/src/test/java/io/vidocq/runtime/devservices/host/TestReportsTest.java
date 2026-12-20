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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261219-54: Surefire copies every system property of the test JVM into each {@code TEST-*.xml}, the dev
 * services' secrets among them, with the default permissions of new files. The directory of the reports is then
 * closed to the other accounts.
 */
class TestReportsTest {

    @Test
    void theReportsOfAProjectAreSurefiresDefault() {
        assertEquals(Path.of("/w/app/target/surefire-reports"), TestReports.of(Path.of("/w/app")));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theDirectoryOfTheReportsIsClosedToOtherAccounts(@TempDir Path dir) throws Exception {
        Path reports = Files.createDirectories(dir.resolve("target/surefire-reports"));
        Files.setPosixFilePermissions(reports, PosixFilePermissions.fromString("rwxr-xr-x"));

        assertTrue(TestReports.restrict(reports));

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(reports)));
    }

    /** Without POSIX permissions (Windows), or when they cannot be changed, nothing happens, and nothing fails. */
    @Test
    void aFileSystemWithoutPosixPermissionsOrARefusalChangesNothing(@TempDir Path dir) {
        assertFalse(TestReports.restrict(dir, null));
        assertFalse(TestReports.restrict(dir, refusing()));
    }

    /** A POSIX view that refuses every change, as for a directory of another account. */
    private static PosixFileAttributeView refusing() {
        return (PosixFileAttributeView) Proxy.newProxyInstance(TestReportsTest.class.getClassLoader(),
                new Class<?>[] {PosixFileAttributeView.class}, (_, _, _) -> {
                    throw new AccessDeniedException("target/surefire-reports");
                });
    }

    @Test
    void aMissingDirectoryIsLeftAlone(@TempDir Path dir) {
        Path reports = dir.resolve("target/surefire-reports");

        assertFalse(TestReports.restrict(reports));

        assertFalse(Files.exists(reports), "nothing created");
    }
}
