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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Coverage for {@link RecompileRunner#detectMavenExecutable(Path)} — the only
 * piece we can verify without spinning a real Maven invocation in unit tests.
 *
 * <p>The end-to-end behavior of {@link RecompileRunner#run()} is exercised by
 * the manual smoke test on {@code vidocq-runtime-cassini-rest-example}.</p>
 */
class RecompileRunnerTest {

    @Test
    void detect_prefers_local_wrapper_when_present(@TempDir Path tmp) throws Exception {
        Path wrapper = tmp.resolve("mvnw");
        Files.writeString(wrapper, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwxr-xr-x"));

        String resolved = RecompileRunner.detectMavenExecutable(tmp);
        assertEquals(wrapper.toAbsolutePath().toString(), resolved,
                "should prefer ./mvnw when it exists and is executable");
    }

    /**
     * BUG-20261031-10: the recompile of {@code vidocq dev} tells {@code check-module-info} it runs under dev, so that
     * the goal opens a package the runtime reaches by reflection instead of failing the recompile.
     */
    @Test
    void the_recompile_runs_check_module_info_in_dev_mode(@TempDir Path tmp) {
        assertEquals(java.util.List.of("mvn", "-ntp", "-q", "process-classes", "-DskipTests",
                        "-Dvidocq.moduleinfo.dev=true"),
                new RecompileRunner(tmp, "mvn").command());
    }

    /**
     * The dev mode says which command it recompiles with, and the {@code MAVEN_ARGS} that command inherits: a
     * {@code -U} there makes every recompile check the remote repositories, many seconds each, with nothing else in
     * the log to say why.
     */
    @Test
    void the_recompile_names_its_command_and_the_maven_args_it_inherits(@TempDir Path tmp) {
        String goals = " -ntp -q process-classes -DskipTests -Dvidocq.moduleinfo.dev=true";
        Path project = tmp.resolve("app");

        assertEquals("./mvnw" + goals,
                new RecompileRunner(project, project.resolve("mvnw").toString()).describe(null));
        assertEquals("../mvnw" + goals + " (MAVEN_ARGS: -U -Dx=1)",
                new RecompileRunner(project, tmp.resolve("mvnw").toString()).describe(" -U -Dx=1 "));
        assertEquals("mvn" + goals, new RecompileRunner(project, "mvn").describe("  "));
    }

    /** A wrapper in a directory above the project is not the project's: another user may have put it there. */
    @Test
    void detect_ignores_a_wrapper_above_the_project(@TempDir Path tmp) throws Exception {
        Path wrapper = tmp.resolve("mvnw");
        Files.writeString(wrapper, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path app = Files.createDirectories(tmp.resolve("work").resolve("app"));
        Files.writeString(app.resolve("pom.xml"), "<project/>");

        assertNotEquals(wrapper.toAbsolutePath().toString(), RecompileRunner.detectMavenExecutable(app));
    }

    @Test
    void detect_finds_the_wrapper_at_the_top_of_the_reactor(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("pom.xml"), "<project/>");
        Path wrapper = tmp.resolve("mvnw");
        Files.writeString(wrapper, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Files.writeString(app.resolve("pom.xml"), "<project/>");

        assertEquals(wrapper.toAbsolutePath().toString(), RecompileRunner.detectMavenExecutable(app));
    }

    @Test
    void detect_falls_back_to_path_when_no_wrapper(@TempDir Path tmp) {
        String resolved = RecompileRunner.detectMavenExecutable(tmp);
        // We accept either "mvn" or "mvn.cmd" depending on the host OS.
        assertTrue(resolved.equals("mvn") || resolved.equals("mvn.cmd"),
                "expected PATH fallback, got: " + resolved);
        assertNotEquals(tmp.resolve("mvnw").toString(), resolved);
    }
}
