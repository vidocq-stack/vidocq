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

import io.vidocq.runtime.maven.dev.VidocqDevMojo;
import io.vidocq.runtime.maven.dev.VidocqTestMojo;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** A parent that declares the plugin has no application: each goal that works on one skips it (BUG-20261205-81). */
class PomProjectTest {

    static Stream<Arguments> goals() {
        return Stream.of(
                arguments("package", new VidocqPackageMojo()),
                arguments("jlink", new VidocqJlinkMojo()),
                arguments("jpackage", new VidocqJpackageMojo()),
                arguments("docker", new VidocqDockerMojo()),
                arguments("generate", new VidocqGenerateMojo()),
                arguments("test-path", new VidocqTestPathMojo()),
                arguments("generate-tests", new VidocqGenerateTestsMojo()),
                arguments("run", new VidocqRunMojo()),
                arguments("dev", new VidocqDevMojo()),
                arguments("test", new VidocqTestMojo()),
                arguments("analyze-deps", new VidocqAnalyzeDepsMojo()),
                arguments("build-info", new VidocqBuildInfoMojo()),
                arguments("checkpom", new VidocqCheckPomMojo()),
                arguments("check-module-info", new VidocqCheckModuleInfoMojo()),
                arguments("module-provides", new VidocqModuleProvidesMojo()),
                arguments("complete-module-info", new VidocqCompleteModuleInfoMojo()));
    }

    /** Nothing but the project is set: a goal that went on would fail. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("goals")
    void aPomProjectIsSkippedWithOneLine(String goal, AbstractMojo mojo) throws Exception {
        List<String> lines = new ArrayList<>();
        mojo.setLog(new Lines(lines));
        Field project = mojo.getClass().getDeclaredField("project");
        project.setAccessible(true);
        project.set(mojo, project("pom"));

        mojo.execute();

        assertEquals(List.of("Vidocq " + goal + ": skipped, shop-parent is a pom project"), lines);
    }

    @Test
    void anotherPackagingIsNotSkipped() {
        List<String> lines = new ArrayList<>();

        assertFalse(PomProject.skipped(project("jar"), "package", new Lines(lines)));
        assertEquals(List.of(), lines);
    }

    /** Maven would check a required parameter before the goal can skip a pom project. */
    @Test
    void anApplicationWithoutAMainModuleIsTold() {
        var run = new VidocqRunMojo();
        var dev = new VidocqDevMojo();

        assertTrue(assertThrows(MojoExecutionException.class, run::execute).getMessage()
                .startsWith("vidocq:run needs the application's module: set vidocq.mainModule"));
        assertTrue(assertThrows(MojoExecutionException.class, dev::execute).getMessage()
                .startsWith("vidocq:dev needs the application's module: set vidocq.mainModule"));
    }

    private static MavenProject project(String packaging) {
        MavenProject project = new MavenProject();
        project.setArtifactId("shop-parent");
        project.setPackaging(packaging);
        return project;
    }

    private static final class Lines extends SystemStreamLog {

        private final List<String> lines;

        Lines(List<String> lines) {
            this.lines = lines;
        }

        @Override
        public void info(CharSequence content) {
            lines.add(content.toString());
        }
    }
}
