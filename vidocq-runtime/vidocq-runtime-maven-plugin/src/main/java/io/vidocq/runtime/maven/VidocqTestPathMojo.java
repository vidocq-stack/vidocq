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

import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * Names the runtime dependencies of the application for the application {@code @VidocqIntegrationTest} starts, in the
 * project property {@value #PROPERTY}, which {@code vidocq-runtime-parent} hands to Surefire as a system property.
 *
 * <p>Surefire puts on the module path only the dependencies the application module requires; a runtime dependency
 * no module requires, a JDBC driver for one, stays on the class path of the tests, and the application never saw
 * it, while {@code vidocq:dev} and the packaged application have it on their module path (BUG-20261030-06).</p>
 *
 * <p>The same path goes to {@value #FILE} in the build directory: a test an IDE starts gets no property from
 * Surefire, and {@code vidocq-runtime-junit} reads the file then.</p>
 *
 * <p>When Surefire runs the tests of a module that has a descriptor on the class path ({@code useModulePath} false,
 * as {@code vidocq-runtime-parent} sets it), the goal also adds the module path of those jars to the {@code argLine}
 * property, which Surefire's {@code @{argLine}} reads, and leaves them off the class path
 * ({@code maven.test.dependency.excludes}): the libraries are named modules of the test JVM, and the application
 * module, off its module path, is only in the layer of the in-process {@code @VidocqTest} (BUG-20261219-60).</p>
 *
 * <p>{@value #LAYOUT_FILE} in the build directory names that layout for an IDE plugin, which starts a test without
 * Surefire: {@value #CLASS_PATH_LAYOUT} when the goal handed the module path to {@code argLine}, so the application
 * module runs on the class path and its libraries on the module path; {@value #MODULE_PATH_LAYOUT} otherwise, when
 * the layout is Surefire's own. The plugin reads the file rather than {@code useModulePath}, which the extension of
 * this plugin may set in the model of the build only.</p>
 *
 * <p>Bound to {@code process-test-classes} by {@code vidocq-runtime-parent}.</p>
 */
@Mojo(name = "test-path",
      defaultPhase = LifecyclePhase.PROCESS_TEST_CLASSES,
      requiresDependencyResolution = ResolutionScope.RUNTIME,
      threadSafe = true)
public class VidocqTestPathMojo extends AbstractMojo {

    /** The property, read by Surefire's configuration in the parent and by {@code vidocq-runtime-junit}. */
    static final String PROPERTY = "vidocq.test.runtimePath";

    /** The file, in the build directory, that {@code vidocq-runtime-junit} reads when the property is missing. */
    public static final String FILE = "vidocq-test-runtime-path";

    /** The file, in the build directory, that names the layout Maven gives the tests, for an IDE plugin. */
    public static final String LAYOUT_FILE = "vidocq-test-layout";

    /** The application module on the class path, its libraries on the module path of {@code argLine}. */
    public static final String CLASS_PATH_LAYOUT = "class-path";

    /** The layout Surefire chose itself: the module path for a module with a descriptor. */
    public static final String MODULE_PATH_LAYOUT = "module-path";

    private static final Set<String> RUNTIME_SCOPES = Set.of(Artifact.SCOPE_COMPILE, Artifact.SCOPE_RUNTIME);

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    File buildDirectory;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    File outputDirectory;

    @Parameter(defaultValue = "${session}", readonly = true)
    MavenSession session;

    @Override
    public void execute() throws MojoExecutionException {
        if (PomProject.skipped(project, "test-path", getLog())) {
            return;
        }
        String path = runtimePath(project.getArtifacts(), buildDirectory.toPath());
        project.getProperties().setProperty(PROPERTY, path);
        // A test an IDE starts gets no property from Surefire: vidocq-runtime-junit reads this file instead.
        write(FILE, path);
        boolean handedOver = outputDirectory != null
                && Files.isRegularFile(outputDirectory.toPath().resolve("module-info.class"))
                && handOverTheModulePath(path);
        // An IDE plugin reads the layout Maven gives the tests here, rather than guess it from Surefire's switch.
        write(LAYOUT_FILE, handedOver ? CLASS_PATH_LAYOUT : MODULE_PATH_LAYOUT);
    }

    private void write(String name, String content) throws MojoExecutionException {
        Path file = buildDirectory.toPath().resolve(name);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new MojoExecutionException("Could not write " + file, e);
        }
    }

    /**
     * The module path of the libraries in {@code argLine}, when Surefire runs the tests on the class path.
     *
     * @return whether {@code argLine} got it
     */
    private boolean handOverTheModulePath(String path) {
        var surefire = project.getPlugin(TestModulePath.SUREFIRE);
        Properties user = session == null ? new Properties() : session.getUserProperties();
        Properties properties = project.getProperties();
        if (path.isEmpty() || !TestModulePath.onTheClassPath(surefire, user, properties)) {
            return false;
        }
        String blocked = TestModulePath.blocked(surefire, user);
        if (blocked != null) {
            getLog().warn("Vidocq test-path: " + blocked + ", so the tests do not get the module path of the"
                    + " application's libraries, and an in-process @VidocqTest cannot build its layer. Write"
                    + " <argLine>" + TestModulePath.LATE_ARG_LINE + " ...</argLine>, or run Surefire on the module path"
                    + " (useModulePath true), where a provider of the application module is found twice.");
            return false;
        }
        properties.setProperty(TestModulePath.ARG_LINE,
                TestModulePath.argLine(properties.getProperty(TestModulePath.ARG_LINE), path));
        if (TestModulePath.excludesConfigured(surefire) || user.getProperty(TestModulePath.EXCLUDES_PROPERTY) != null) {
            getLog().info("Vidocq test-path: Surefire's dependency excludes are the project's own; the libraries stay"
                    + " on the class path too, behind their module.");
            return true;
        }
        properties.setProperty(TestModulePath.EXCLUDES_PROPERTY, TestModulePath.excludes(
                properties.getProperty(TestModulePath.EXCLUDES_PROPERTY), project.getArtifacts()));
        return true;
    }

    /**
     * The jars of the compile and runtime dependencies, in the order Maven resolved them; a jar {@code vidocq:generate}
     * enriched is named by its copy under {@code buildDir}, which holds the classes generated for it.
     */
    static String runtimePath(Collection<Artifact> artifacts, Path buildDir) {
        List<String> jars = new ArrayList<>();
        for (Artifact artifact : artifacts) {
            File file = artifact.getFile();
            if (onTheRuntimePath(artifact)) {
                jars.add(EnrichedJars.isEnriched(buildDir, file.toPath())
                        ? EnrichedJars.resolve(buildDir, file.toPath()).toString() : file.getPath());
            }
        }
        return String.join(File.pathSeparator, jars);
    }

    /** Whether {@code artifact} is a jar of the compile or runtime scope, which the runtime path names. */
    static boolean onTheRuntimePath(Artifact artifact) {
        File file = artifact.getFile();
        return RUNTIME_SCOPES.contains(artifact.getScope()) && file != null && file.getName().endsWith(".jar");
    }
}
