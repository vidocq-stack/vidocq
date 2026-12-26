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

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.MavenProject;

/**
 * A Maven project of packaging {@code pom}, a parent or an aggregator. It has no classes and no jar, so a goal that
 * works on an application skips it, as Maven's own plugins do: the plugin may be declared in the {@code <build>} of a
 * parent, or a goal run from the root of a build (BUG-20261205-81).
 */
public final class PomProject {

    private PomProject() {}

    /** Whether {@code goal} has nothing to do in {@code project}, which {@code log} is then told in one line. */
    public static boolean skipped(MavenProject project, String goal, Log log) {
        if (project == null || !"pom".equals(project.getPackaging())) {
            return false;
        }
        log.info("Vidocq " + goal + ": skipped, " + project.getArtifactId() + " is a pom project");
        return true;
    }

    /**
     * Fails {@code goal} without {@code mainModule}. No {@code required} parameter: Maven checks those before the goal
     * runs, so a pom project, which has no main module, would fail instead of being skipped.
     */
    public static void requireMainModule(String mainModule, String goal) throws MojoExecutionException {
        if (mainModule == null || mainModule.isBlank()) {
            throw new MojoExecutionException("vidocq:" + goal + " needs the application's module: set vidocq.mainModule"
                    + " (or <mainModule>) to the name its module-info.java declares.");
        }
    }
}
