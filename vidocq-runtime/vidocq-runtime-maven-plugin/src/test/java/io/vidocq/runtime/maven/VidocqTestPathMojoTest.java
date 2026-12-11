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
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Model;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Surefire puts on the module path only the dependencies the application module requires: a runtime dependency
 * no module requires, a JDBC driver for one, stays on the class path of the tests, and the application that
 * {@code @VidocqIntegrationTest} starts never saw it (BUG-20261030-06). The goal names the runtime dependencies for it.
 */
class VidocqTestPathMojoTest {

    private static Artifact artifact(String artifactId, String scope, String type) {
        Artifact artifact = new DefaultArtifact("org.dep", artifactId, "1.0", scope, type, "",
                new DefaultArtifactHandler(type));
        if (!"pom".equals(type)) {
            artifact.setFile(new File("/m2/" + artifactId + ".jar"));
        }
        return artifact;
    }

    @Test
    void theRuntimePathHoldsTheCompileAndRuntimeJarsOnly() {
        List<Artifact> artifacts = List.of(
                artifact("core", Artifact.SCOPE_COMPILE, "jar"),
                artifact("postgresql", Artifact.SCOPE_RUNTIME, "jar"),
                artifact("servlet-api", Artifact.SCOPE_PROVIDED, "jar"),
                artifact("junit", Artifact.SCOPE_TEST, "jar"),
                artifact("bom", Artifact.SCOPE_COMPILE, "pom"));

        assertEquals(String.join(File.pathSeparator, "/m2/core.jar", "/m2/postgresql.jar"),
                VidocqTestPathMojo.runtimePath(artifacts, Path.of("/nowhere")));
    }

    @Test
    void theGoalHandsTheRuntimePathToSurefireThroughAProjectProperty(@TempDir Path build) throws Exception {
        MavenProject project = new MavenProject(new Model());
        Set<Artifact> artifacts = new LinkedHashSet<>(List.of(artifact("postgresql", Artifact.SCOPE_RUNTIME, "jar")));
        project.setArtifacts(artifacts);
        VidocqTestPathMojo mojo = new VidocqTestPathMojo();
        mojo.project = project;
        mojo.buildDirectory = build.toFile();

        mojo.execute();

        assertEquals("/m2/postgresql.jar", project.getProperties().getProperty(VidocqTestPathMojo.PROPERTY));
    }

    /**
     * A test an IDE starts gets no system property from Surefire: the goal also writes the path under the build
     * directory, where {@code vidocq-runtime-junit} reads it when the property is missing.
     */
    @Test
    void theGoalWritesTheRuntimePathForATestAnIdeStarts(@TempDir Path build) throws Exception {
        MavenProject project = new MavenProject(new Model());
        project.setArtifacts(new LinkedHashSet<>(List.of(artifact("postgresql", Artifact.SCOPE_RUNTIME, "jar"))));
        VidocqTestPathMojo mojo = new VidocqTestPathMojo();
        mojo.project = project;
        mojo.buildDirectory = build.resolve("target").toFile();

        mojo.execute();

        assertEquals("/m2/postgresql.jar",
                Files.readString(build.resolve("target").resolve(VidocqTestPathMojo.FILE)));
    }

    /** A build directory that cannot hold the file fails the goal, with the path in the message. */
    @Test
    void aFileThatCannotBeWrittenFailsTheGoal(@TempDir Path build) throws Exception {
        MavenProject project = new MavenProject(new Model());
        project.setArtifacts(new LinkedHashSet<>());
        VidocqTestPathMojo mojo = new VidocqTestPathMojo();
        mojo.project = project;
        mojo.buildDirectory = Files.writeString(build.resolve("target"), "a file, not a directory").toFile();

        org.apache.maven.plugin.MojoExecutionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                org.apache.maven.plugin.MojoExecutionException.class, mojo::execute);
        org.junit.jupiter.api.Assertions.assertTrue(failure.getMessage().contains(VidocqTestPathMojo.FILE),
                failure.getMessage());
    }

    /**
     * The application {@code @VidocqIntegrationTest} starts runs the copy {@code vidocq:generate} enriched of a
     * dependency, as {@code vidocq dev} and the packaged application do: the generated classes are in the copy only.
     */
    @Test
    void anEnrichedDependencyIsNamedByItsCopy(@TempDir Path build) throws Exception {
        Path copy = build.resolve(EnrichedJars.DIR_NAME).resolve("books.jar");
        Files.createDirectories(copy.getParent());
        Files.writeString(copy, "enriched");

        assertEquals(String.join(File.pathSeparator, copy.toString(), "/m2/core.jar"),
                VidocqTestPathMojo.runtimePath(List.of(artifact("books", Artifact.SCOPE_COMPILE, "jar"),
                        artifact("core", Artifact.SCOPE_COMPILE, "jar")), build));
    }
}
