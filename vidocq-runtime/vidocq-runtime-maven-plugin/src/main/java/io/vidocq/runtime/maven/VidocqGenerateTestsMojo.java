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

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Freezes the build compatible extensions over the deployment an in-process {@code @VidocqTest} starts with: the
 * test output, the application's classes, then the jars of the test class path. {@code vidocq:generate} froze them
 * at {@code process-classes}, before the tests compiled, so no extension saw a test bean; this goal writes its record
 * in {@code target/test-classes} under the main record's names, where it shadows the main record as the test round's
 * indexes shadow the main ones (vauban#101). The main record stays as it is, for packaging.
 *
 * <p>Without test classes the goal does nothing; an IDE that runs a test before {@code process-test-classes} starts
 * as without a freeze, and the startup report says so.</p>
 */
@Mojo(name = "generate-tests",
      defaultPhase = LifecyclePhase.PROCESS_TEST_CLASSES,
      requiresDependencyResolution = ResolutionScope.TEST)
public class VidocqGenerateTestsMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    private File outputDirectory;

    @Parameter(defaultValue = "${project.build.testOutputDirectory}", readonly = true)
    private File testOutputDirectory;

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File buildDirectory;

    /** Skips the goal, as it skips {@code vidocq:generate}. */
    @Parameter(property = "vidocq.generate.skip", defaultValue = "false")
    private boolean skip;

    /** No test runs ({@code -DskipTests}), so no test record is needed. */
    @Parameter(property = "skipTests", defaultValue = "false")
    private boolean skipTests;

    /** {@code false} leaves no test record, and removes the one an earlier build left. */
    @Parameter(property = "vidocq.freezeExtensions", defaultValue = "true")
    private boolean freezeExtensions;

    /** Class names of build compatible extensions the container start runs again even when they are frozen. */
    @Parameter(property = "vidocq.startExtensions")
    private List<String> startExtensions;

    @Override
    public void execute() {
        if (PomProject.skipped(project, "generate-tests", getLog())) {
            return;
        }
        if (skipTests) {
            getLog().info("Vidocq - vidocq:generate-tests skipped (skipTests)");
            return;
        }
        if (skip) {
            getLog().info("Vidocq - vidocq:generate-tests skipped (vidocq.generate.skip)");
            return;
        }
        Path testClasses = testOutputDirectory.toPath();
        if (!Files.isDirectory(testClasses)) {
            getLog().debug("Vidocq - no test classes, no test record of the build compatible extensions");
            return;
        }
        if (!freezeExtensions) {
            io.vidocq.jakartaee.vauban.core.extensions.FrozenExtensions.delete(testClasses);
            return;
        }
        List<Path> deployment = new ArrayList<>();
        deployment.add(testClasses);
        if (Files.isDirectory(outputDirectory.toPath())) {
            deployment.add(outputDirectory.toPath());
        }
        deployment.addAll(VidocqGenerateMojo.shippedJars(project, buildDirectory.toPath(), true));
        VidocqGenerateMojo.freeze(deployment, testClasses, startExtensions == null ? List.of() : startExtensions,
                getClass().getClassLoader(), getLog());
    }
}
