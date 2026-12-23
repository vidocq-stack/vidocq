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
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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

    /** A project whose Surefire runs on the class path, with JaCoCo's agent in {@code argLine}. */
    private static MavenProject onTheClassPath(Xpp3Dom surefireConfiguration) {
        Model model = new Model();
        model.setBuild(new Build());
        Plugin surefire = new Plugin();
        surefire.setGroupId("org.apache.maven.plugins");
        surefire.setArtifactId("maven-surefire-plugin");
        surefire.setConfiguration(surefireConfiguration);
        model.getBuild().addPlugin(surefire);
        model.getProperties().setProperty("surefire.useModulePath", "false");
        model.getProperties().setProperty("argLine", "-javaagent:jacoco.jar");
        MavenProject project = new MavenProject(model);
        project.setArtifacts(new LinkedHashSet<>(List.of(artifact("core", Artifact.SCOPE_COMPILE, "jar"),
                artifact("junit", Artifact.SCOPE_TEST, "jar"))));
        return project;
    }

    private static VidocqTestPathMojo mojo(MavenProject project, Path build, boolean descriptor) throws Exception {
        Path classes = Files.createDirectories(build.resolve("classes"));
        if (descriptor) {
            Files.writeString(classes.resolve("module-info.class"), "a descriptor");
        }
        VidocqTestPathMojo mojo = new VidocqTestPathMojo();
        mojo.project = project;
        mojo.buildDirectory = build.toFile();
        mojo.outputDirectory = classes.toFile();
        return mojo;
    }

    /**
     * Surefire runs the tests on the class path: the libraries go on the module path of the test JVM, after the
     * {@code argLine} of the build, and leave the class path, so that the application module is resolved only in the
     * layer of the in-process {@code @VidocqTest} (BUG-20261219-60).
     */
    @Test
    void onTheClassPathTheLibrariesGetAModulePathOfTheirOwn(@TempDir Path build) throws Exception {
        MavenProject project = onTheClassPath(null);

        mojo(project, build, true).execute();

        assertEquals("-javaagent:jacoco.jar --module-path /m2/core.jar --add-modules ALL-MODULE-PATH",
                project.getProperties().getProperty("argLine"));
        assertEquals("org.dep:core", project.getProperties().getProperty("maven.test.dependency.excludes"));
    }

    /** Surefire on the module path puts the module there itself: the argument line stays the build's. */
    @Test
    void onTheModulePathTheArgLineStays(@TempDir Path build) throws Exception {
        MavenProject project = onTheClassPath(null);
        project.getProperties().setProperty("surefire.useModulePath", "true");

        mojo(project, build, true).execute();

        assertEquals("-javaagent:jacoco.jar", project.getProperties().getProperty("argLine"));
        assertNull(project.getProperties().getProperty("maven.test.dependency.excludes"));
    }

    /** A module without a descriptor runs on the class path as it always did. */
    @Test
    void withoutADescriptorTheArgLineStays(@TempDir Path build) throws Exception {
        MavenProject project = onTheClassPath(null);

        mojo(project, build, false).execute();

        assertEquals("-javaagent:jacoco.jar", project.getProperties().getProperty("argLine"));
    }

    /** An {@code <argLine>} without {@code @{argLine}} cannot carry it: the libraries stay on the class path. */
    @Test
    void anArgLineThatCannotCarryItLeavesTheLibrariesOnTheClassPath(@TempDir Path build) throws Exception {
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom argLine = new Xpp3Dom("argLine");
        argLine.setValue("-Xmx1g");
        configuration.addChild(argLine);
        MavenProject project = onTheClassPath(configuration);

        mojo(project, build, true).execute();

        assertEquals("-javaagent:jacoco.jar", project.getProperties().getProperty("argLine"));
        assertNull(project.getProperties().getProperty("maven.test.dependency.excludes"));
    }

    private static String layout(Path build) throws Exception {
        return Files.readString(build.resolve(VidocqTestPathMojo.LAYOUT_FILE));
    }

    /** An IDE that starts a test reads the layout Maven gives it, which Surefire's switch alone does not tell. */
    @Test
    void theGoalRecordsTheClassPathWhenItHandsTheModulePathToSurefire(@TempDir Path build) throws Exception {
        mojo(onTheClassPath(null), build, true).execute();

        assertEquals(VidocqTestPathMojo.CLASS_PATH_LAYOUT, layout(build));
        assertEquals("class-path", VidocqTestPathMojo.CLASS_PATH_LAYOUT);
    }

    @Test
    void theGoalRecordsTheModulePathWhenSurefireRunsThere(@TempDir Path build) throws Exception {
        MavenProject project = onTheClassPath(null);
        project.getProperties().setProperty("surefire.useModulePath", "true");

        mojo(project, build, true).execute();

        assertEquals(VidocqTestPathMojo.MODULE_PATH_LAYOUT, layout(build));
        assertEquals("module-path", VidocqTestPathMojo.MODULE_PATH_LAYOUT);
    }

    @Test
    void theGoalRecordsTheModulePathWithoutADescriptor(@TempDir Path build) throws Exception {
        mojo(onTheClassPath(null), build, false).execute();

        assertEquals(VidocqTestPathMojo.MODULE_PATH_LAYOUT, layout(build));
    }

    @Test
    void theGoalRecordsTheModulePathWhenTheArgLineCannotCarryIt(@TempDir Path build) throws Exception {
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom argLine = new Xpp3Dom("argLine");
        argLine.setValue("-Xmx1g");
        configuration.addChild(argLine);

        mojo(onTheClassPath(configuration), build, true).execute();

        assertEquals(VidocqTestPathMojo.MODULE_PATH_LAYOUT, layout(build));
    }

    /** The dependency excludes the project configures are its own: the module path still goes in. */
    @Test
    void theExcludesOfTheProjectAreLeftAlone(@TempDir Path build) throws Exception {
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom excludes = new Xpp3Dom("classpathDependencyExcludes");
        Xpp3Dom one = new Xpp3Dom("classpathDependencyExclude");
        one.setValue("org.other:x");
        excludes.addChild(one);
        configuration.addChild(excludes);
        MavenProject project = onTheClassPath(configuration);

        mojo(project, build, true).execute();

        assertEquals("-javaagent:jacoco.jar --module-path /m2/core.jar --add-modules ALL-MODULE-PATH",
                project.getProperties().getProperty("argLine"));
        assertNull(project.getProperties().getProperty("maven.test.dependency.excludes"));
    }
}
