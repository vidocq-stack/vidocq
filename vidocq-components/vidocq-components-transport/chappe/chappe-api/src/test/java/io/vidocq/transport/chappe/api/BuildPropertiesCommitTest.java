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
package io.vidocq.transport.chappe.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/**
 * {@code chappe-build.properties} names the commit the classes were built from, in a linked worktree too
 * ({@code git worktree add}): git-commit-id-maven-plugin, which filled it before, named the main checkout's commit
 * there (Vidocq/vidocq#713). The build fills it from the build identity of {@code io.vidocq:vidocq-parent}.
 */
class BuildPropertiesCommitTest {

    @Test
    void theCommitIsTheOneOfTheCheckoutTheBuildRanIn() throws IOException, InterruptedException {
        String head = gitHead();
        assumeTrue(head != null, "no git command, or not a git checkout: nothing to compare with");
        Properties built = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream("/chappe-build.properties")) {
            assertNotNull(in, "chappe-build.properties");
            built.load(in);
        }

        assertEquals(head, built.getProperty("chappe.git.commit"));
    }

    /** {@code git rev-parse --short=8 HEAD} in the module's directory, or {@code null} when git cannot tell. */
    private static String gitHead() throws IOException, InterruptedException {
        Process git;
        try {
            git = new ProcessBuilder(
                            "git", "-C", Path.of("").toAbsolutePath().toString(), "rev-parse", "--short=8", "HEAD")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException _) {
            return null;
        }
        String output = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (!git.waitFor(30, TimeUnit.SECONDS) || git.exitValue() != 0 || output.isEmpty()) {
            return null;
        }
        return output;
    }
}
