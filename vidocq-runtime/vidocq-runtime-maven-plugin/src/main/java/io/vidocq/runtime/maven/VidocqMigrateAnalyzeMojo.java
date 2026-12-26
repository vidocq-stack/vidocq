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

import io.vidocq.runtime.tooling.MigrationAnalyzer;
import io.vidocq.runtime.tooling.MigrationReport;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import java.io.File;

/**
 * Reports what moves to Vidocq from another runtime, as {@code vidocq migrate analyze} does: both print the report of
 * {@link MigrationAnalyzer}, which reads the project's sources and changes nothing (Vidocq/vidocq#1402).
 *
 * <pre>mvn vidocq:migrate-analyze [-Dvidocq.migrate.directory=&lt;dir&gt;] [-Dvidocq.migrate.from=&lt;source&gt;]
 *     [-Dvidocq.migrate.failOnBlockers]</pre>
 *
 * <p>Has no default phase. It needs neither a project nor its dependencies, and runs once, for the tree it is started
 * in. A project that is not Vidocq's yet does not declare this plugin: name it in full,
 * {@code mvn io.vidocq.runtime:vidocq-runtime-maven-plugin:<version>:migrate-analyze}. The build fails only for
 * {@code -Dvidocq.migrate.failOnBlockers} and a blocker, or for a source or a directory the analysis cannot use.</p>
 */
@Mojo(name = "migrate-analyze",
      requiresProject = false,
      aggregator = true,
      threadSafe = true)
public class VidocqMigrateAnalyzeMojo extends AbstractMojo {

    /** The project to analyse: the directory Maven runs in. */
    @Parameter(property = "vidocq.migrate.directory", defaultValue = "${basedir}")
    private File directory;

    /**
     * Where the project comes from: {@code spring-boot}, {@code quarkus}, {@code jakarta-ee-server},
     * {@code open-liberty}, {@code glassfish} or {@code wildfly}. Found in the project by default.
     */
    @Parameter(property = "vidocq.migrate.from")
    private String from;

    /** Fail the build when the report has a blocker, a thing that has no Vidocq counterpart yet. */
    @Parameter(property = "vidocq.migrate.failOnBlockers", defaultValue = "false")
    private boolean failOnBlockers;

    @Override
    public void execute() throws MojoFailureException {
        MigrationReport report;
        try {
            report = MigrationAnalyzer.analyze(directory.toPath(), from);
        } catch (IllegalArgumentException e) {
            throw new MojoFailureException("vidocq:migrate-analyze: " + e.getMessage(), e);
        }
        report.toText().lines().forEach(getLog()::info);
        int blockers = report.summary().noneYet();
        if (failOnBlockers && blockers > 0) {
            throw new MojoFailureException("vidocq:migrate-analyze: " + blockers
                    + (blockers == 1 ? " blocker" : " blockers") + " (-Dvidocq.migrate.failOnBlockers), see the report");
        }
    }
}
