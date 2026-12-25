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
package io.vidocq.buildinfo;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Model;
import org.apache.maven.model.Resource;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.MavenProjectHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The api-inventory goal (Vidocq/vidocq#288) runs on the build root: it hands the writer of the inventory, a tool of
 * vidocq-runtime-tooling found by name on the plugin's class path, the key descriptions of the modules the release BOM
 * manages and the descriptors of the published plugins, as the sources of the reactor hold them, then attaches the
 * file to the build root. The tool here is {@link RecordingInventoryTool}, which records what it is given.
 */
class ApiInventoryMojoTest {

    private static final String KEYS = "META-INF/vidocq/config-user-keys.properties";
    private static final String DESCRIPTOR = "META-INF/maven/plugin.xml";

    @TempDir
    Path dir;

    private final List<String> attached = new ArrayList<>();

    @BeforeEach
    void forget() {
        RecordingInventoryTool.calls.clear();
        RecordingInventoryTool.exitCode = 0;
    }

    @Test
    void theToolReadsTheKeysOfTheManagedModulesAndTheDescriptorsOfThePublishedPlugins() throws Exception {
        MavenProject root = project("io.vidocq", "vidocq-build", "pom");
        MavenProject bom = project("io.vidocq.runtime", "vidocq-runtime-bom", "pom");
        manage(bom, "io.vidocq.runtime", "vidocq-runtime-core");
        manage(bom, "io.vidocq.runtime", "vidocq-runtime-quiet");
        MavenProject core = project("io.vidocq.runtime", "vidocq-runtime-core", "jar");
        Path coreResources = resources(core, KEYS);
        MavenProject quiet = project("io.vidocq.runtime", "vidocq-runtime-quiet", "jar");
        resources(quiet, "META-INF/other.txt");
        MavenProject unmanaged = project("io.vidocq.runtime", "vidocq-runtime-example", "jar");
        resources(unmanaged, KEYS);
        MavenProject plugin = project("io.vidocq", "acme-maven-plugin", "maven-plugin");
        Path pluginResources = resources(plugin, DESCRIPTOR);
        MavenProject testPlugin = project("io.vidocq", "test-maven-plugin", "maven-plugin");
        testPlugin.getProperties().setProperty("maven.deploy.skip", "true");
        resources(testPlugin, DESCRIPTOR);
        ApiInventoryMojo mojo = mojo(root);

        mojo.run(List.of(root, bom, core, quiet, unmanaged, plugin, testPlugin));

        assertEquals(List.of(List.of(
                "--output", mojo.outputFile.getPath(),
                "--keys", coreResources.toString(),
                "--plugin", pluginResources.resolve(DESCRIPTOR).toString())), RecordingInventoryTool.recorded(),
                "the modules the BOM does not manage, those with no description and the plugins that are not deployed"
                        + " are left out");
        assertEquals(List.of("txt:api-inventory:" + mojo.outputFile), attached);
    }

    @Test
    void aPublishedPluginWithoutADescriptorInItsSourcesStopsTheBuild() throws Exception {
        MavenProject root = project("io.vidocq", "vidocq-build", "pom");
        MavenProject bom = project("io.vidocq.runtime", "vidocq-runtime-bom", "pom");
        MavenProject plugin = project("io.vidocq", "generated-maven-plugin", "maven-plugin");
        resources(plugin, "META-INF/other.txt");

        MojoExecutionException failure = assertThrows(MojoExecutionException.class,
                () -> mojo(root).run(List.of(root, bom, plugin)));

        assertTrue(failure.getMessage().contains("io.vidocq:generated-maven-plugin"), failure.getMessage());
        assertTrue(RecordingInventoryTool.calls.isEmpty());
    }

    @Test
    void aPublishedPluginNamedAsUnreadIsLeftOutAndTheOthersAreRead() throws Exception {
        MavenProject root = project("io.vidocq", "vidocq-build", "pom");
        MavenProject bom = project("io.vidocq.runtime", "vidocq-runtime-bom", "pom");
        MavenProject generated = project("io.vidocq", "generated-maven-plugin", "maven-plugin");
        resources(generated, "META-INF/other.txt");
        MavenProject written = project("io.vidocq", "written-maven-plugin", "maven-plugin");
        Path writtenResources = resources(written, DESCRIPTOR);
        ApiInventoryMojo mojo = mojo(root);
        mojo.unreadPlugins = " io.vidocq:generated-maven-plugin , io.vidocq:gone-maven-plugin";

        mojo.run(List.of(root, bom, generated, written));

        assertEquals(List.of(List.of("--output", mojo.outputFile.getPath(),
                "--plugin", writtenResources.resolve(DESCRIPTOR).toString())), RecordingInventoryTool.recorded());
    }

    @Test
    void withoutTheBomThereIsNothingToSayWhatIsPublished() {
        MavenProject root = project("io.vidocq", "vidocq-build", "pom");

        MojoExecutionException failure = assertThrows(MojoExecutionException.class,
                () -> mojo(root).run(List.of(root)));

        assertTrue(failure.getMessage().contains("io.vidocq.runtime:vidocq-runtime-bom"), failure.getMessage());
    }

    @Test
    void aFailureOfTheToolFailsTheGoalAndAttachesNothing() {
        MavenProject root = project("io.vidocq", "vidocq-build", "pom");
        MavenProject bom = project("io.vidocq.runtime", "vidocq-runtime-bom", "pom");
        RecordingInventoryTool.exitCode = 1;

        assertThrows(MojoExecutionException.class, () -> mojo(root).run(List.of(root, bom)));

        assertTrue(attached.isEmpty());
    }

    @Test
    void attachFalseWritesTheFileOnly() throws Exception {
        MavenProject root = project("io.vidocq", "vidocq-build", "pom");
        MavenProject bom = project("io.vidocq.runtime", "vidocq-runtime-bom", "pom");
        ApiInventoryMojo mojo = mojo(root);
        mojo.attach = false;

        mojo.run(List.of(root, bom));

        assertEquals(1, RecordingInventoryTool.calls.size());
        assertTrue(attached.isEmpty());
    }

    @Test
    void skipRunsNothing() throws Exception {
        ApiInventoryMojo mojo = mojo(project("io.vidocq", "vidocq-build", "pom"));
        mojo.skip = true;

        mojo.execute();

        assertTrue(RecordingInventoryTool.calls.isEmpty());
        assertFalse(Files.exists(mojo.outputFile.toPath()));
    }

    private ApiInventoryMojo mojo(MavenProject root) {
        ApiInventoryMojo mojo = new ApiInventoryMojo();
        mojo.project = root;
        mojo.outputFile = dir.resolve("target/api-inventory.txt").toFile();
        mojo.attach = true;
        mojo.bom = "io.vidocq.runtime:vidocq-runtime-bom";
        mojo.unreadPlugins = "";
        mojo.projectHelper = new RecordingHelper(attached);
        return mojo;
    }

    private MavenProject project(String groupId, String artifactId, String packaging) {
        Model model = new Model();
        model.setGroupId(groupId);
        model.setArtifactId(artifactId);
        model.setVersion("1.0.0");
        model.setPackaging(packaging);
        MavenProject project = new MavenProject(model);
        project.setFile(dir.resolve(artifactId).resolve("pom.xml").toFile());
        return project;
    }

    private static void manage(MavenProject bom, String groupId, String artifactId) {
        if (bom.getModel().getDependencyManagement() == null) {
            bom.getModel().setDependencyManagement(new DependencyManagement());
        }
        Dependency dependency = new Dependency();
        dependency.setGroupId(groupId);
        dependency.setArtifactId(artifactId);
        dependency.setVersion("1.0.0");
        bom.getModel().getDependencyManagement().addDependency(dependency);
    }

    /** A resource directory of the project holding one file, and a second one, with a target path, holding it too. */
    private Path resources(MavenProject project, String file) throws IOException {
        Path base = dir.resolve(project.getArtifactId());
        Path resources = base.resolve("src/main/resources");
        Files.createDirectories(resources.resolve(file).getParent());
        Files.writeString(resources.resolve(file), "x");
        Path wrapper = base.resolve("wrapper");
        Files.createDirectories(wrapper.resolve(file).getParent());
        Files.writeString(wrapper.resolve(file), "x");
        Resource shifted = new Resource();
        shifted.setDirectory(wrapper.toString());
        shifted.setTargetPath("META-INF/elsewhere");
        Resource plain = new Resource();
        plain.setDirectory(resources.toString());
        project.getBuild().addResource(shifted);
        project.getBuild().addResource(plain);
        return resources;
    }

    /** Records each artifact attached, as {@code type:classifier:file}. */
    private record RecordingHelper(List<String> attached) implements MavenProjectHelper {

        @Override
        public void attachArtifact(MavenProject project, File artifactFile, String artifactClassifier) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void attachArtifact(MavenProject project, String artifactType, File artifactFile) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void attachArtifact(MavenProject project, String artifactType, String artifactClassifier,
                File artifactFile) {
            attached.add(artifactType + ":" + artifactClassifier + ":" + artifactFile);
        }

        @Override
        public void addResource(MavenProject project, String resourceDirectory, List<String> includes,
                List<String> excludes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addTestResource(MavenProject project, String resourceDirectory, List<String> includes,
                List<String> excludes) {
            throw new UnsupportedOperationException();
        }
    }
}
