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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The dev services' secrets of a {@code vidocq:dev} or {@code vidocq:test} run reach the test JVM from the file its
 * Maven names, not from the command line nor from Surefire's copies of the properties (BUG-20261219-42).
 */
class DevSecretsTest {

    @TempDir
    Path dir;

    /** Each secret becomes a system property; a value the test JVM already holds wins, as it did over a {@code -D}. */
    @Test
    void theSecretsOfTheFileJoinTheSystemPropertiesTheJvmDoesNotSetYet() throws Exception {
        Path file = Files.writeString(dir.resolve("secrets.properties"), """
                vidocq.pool.password=s3cret
                vidocq.pool.other.password=from-the-file
                vidocq.dev.provided.vidocq.pool.password=postgres
                """);
        Properties system = new Properties();
        system.setProperty(DevSecrets.FILE_PROPERTY, file.toString());
        system.setProperty("vidocq.pool.other.password", "set-by-the-project");

        DevSecrets.load(system);

        assertEquals("s3cret", system.getProperty("vidocq.pool.password"));
        assertEquals("postgres", system.getProperty("vidocq.dev.provided.vidocq.pool.password"));
        assertEquals("set-by-the-project", system.getProperty("vidocq.pool.other.password"));
        assertTrue(Files.exists(file), "the plugin deletes it, once every forked JVM of the run read it");
    }

    /** Outside such a run, nothing is read; a file that cannot be read leaves the properties as they are. */
    @Test
    void noFileOrAnUnreadableOneChangesNothing() {
        Properties none = new Properties();
        DevSecrets.load(none);
        assertEquals(new Properties(), none);

        Properties blank = new Properties();
        blank.setProperty(DevSecrets.FILE_PROPERTY, " ");
        DevSecrets.load(blank);
        assertEquals(1, blank.size());

        Properties missing = new Properties();
        missing.setProperty(DevSecrets.FILE_PROPERTY, dir.resolve("gone.properties").toString());
        DevSecrets.load(missing);
        assertEquals(1, missing.size());
    }
}
