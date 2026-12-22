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

import org.apache.maven.model.Model;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The API compatibility gate (Vidocq/vidocq#288) compares the packages a module exports to every module, against the
 * latest release or a baseline named by property. The goal computes that scope from the module itself and hands it to
 * japicmp through project properties; a module with nothing to compare switches the comparison off.
 */
class ApiScopeMojoTest {

    private static final String INCLUDES = "vidocq.japicmp.includes";
    private static final String EXCLUDES = "vidocq.japicmp.excludes";
    private static final String PATTERN = "vidocq.japicmp.old-version-pattern";
    private static final String SKIP = "japicmp.skip";

    @TempDir
    Path dir;

    @Test
    void theExportedPackagesAreWhatJapicmpIncludes() throws Exception {
        ApiScopeMojo mojo = mojo("api", """
                module com.acme.api {
                    exports com.acme.api;
                    exports com.acme.api.settings;
                    exports com.acme.api.internal to com.acme.core;
                }
                """, "com.acme.api", "com.acme.api.settings", "com.acme.api.internal");

        mojo.execute();

        assertEquals("com.acme.api;com.acme.api.settings", mojo.project.getProperties().getProperty(INCLUDES));
        assertNull(mojo.project.getProperties().getProperty(SKIP), "there is something to compare");
        assertEquals("*.internal;com.acme.api.internal", mojo.project.getProperties().getProperty(EXCLUDES),
                "a package below an API package that is not API is excluded: japicmp's filter takes what is below");
        assertEquals("\\d+\\.\\d+\\.\\d+", mojo.project.getProperties().getProperty(PATTERN));
    }

    @Test
    void aModuleWithNoPublicApiIsLeftOut() throws Exception {
        ApiScopeMojo transport = mojo("http", """
                module com.acme.http {
                    exports com.acme.http to com.acme.core;
                    exports com.acme.http.internal;
                }
                """, "com.acme.http", "com.acme.http.internal");
        ApiScopeMojo noDescriptor = mojo("legacy", null);

        transport.execute();
        noDescriptor.execute();

        assertEquals("true", transport.project.getProperties().getProperty(SKIP));
        assertEquals("true", noDescriptor.project.getProperties().getProperty(SKIP));
    }

    @Test
    void aPomModuleAndASkipDoNothing() throws Exception {
        ApiScopeMojo pom = mojo("parent", "module com.acme.p { exports com.acme.p; }\n", "com.acme.p");
        pom.project.getModel().setPackaging("pom");
        ApiScopeMojo skipped = mojo("skipped", "module com.acme.s { exports com.acme.s; }\n", "com.acme.s");
        skipped.skip = true;

        pom.execute();
        skipped.execute();

        assertNull(pom.project.getProperties().getProperty(INCLUDES));
        assertNull(skipped.project.getProperties().getProperty(INCLUDES));
    }

    @Test
    void aModuleOutsideThePromiseIsLeftOutByName() throws Exception {
        ApiScopeMojo mojo = mojo("vauban-core", "module com.acme.v { exports com.acme.v; }\n", "com.acme.v");
        mojo.outOfScope = "other-core, vauban-core";

        mojo.execute();

        assertEquals("true", mojo.project.getProperties().getProperty(SKIP));
    }

    @Test
    void theExclusionFileFeedsJapicmp() throws Exception {
        ApiScopeMojo mojo = mojo("api", "module com.acme.api { exports com.acme.api; }\n", "com.acme.api");
        Files.writeString(mojo.excludesFile.toPath(), """
                com.acme.api.Gone | removed on purpose, Vidocq/vidocq#1 | 2027-03-01
                com.acme.api.Kept#old() | replaced by newer() | 2027-03-02
                """);

        mojo.execute();

        assertEquals("*.internal;com.acme.api.Gone;com.acme.api.Kept#old()", mojo.project.getProperties().getProperty(EXCLUDES));
    }

    @Test
    void aBadExclusionFileStopsTheBuild() throws Exception {
        ApiScopeMojo mojo = mojo("api", "module com.acme.api { exports com.acme.api; }\n", "com.acme.api");
        Files.writeString(mojo.excludesFile.toPath(), "com.acme.api.Gone | | 2027-03-01\n");

        MojoExecutionException stopped = assertThrows(MojoExecutionException.class, mojo::execute);

        assertTrue(stopped.getMessage().contains("japicmp-excludes.txt:1"), stopped.getMessage());
    }

    @Test
    void theBaselineIsAVersionNotARegularExpression() throws Exception {
        ApiScopeMojo mojo = mojo("api", "module com.acme.api { exports com.acme.api; }\n", "com.acme.api");
        mojo.baseline = "1.0.0-RC1";

        mojo.execute();

        assertEquals("1\\.0\\.0-RC1", mojo.project.getProperties().getProperty(PATTERN));
        assertTrue("1.0.0-RC1".matches(mojo.project.getProperties().getProperty(PATTERN)));
        assertTrue(!"1x0y0-RC1".matches(mojo.project.getProperties().getProperty(PATTERN)));
    }

    private ApiScopeMojo mojo(String artifactId, String moduleInfo, String... packages) throws IOException {
        Path base = Files.createDirectories(dir.resolve(artifactId));
        Path classes = moduleInfo == null
                ? Files.createDirectories(base.resolve("target/classes"))
                : CompiledModule.in(base, moduleInfo, packages);
        Model model = new Model();
        model.setGroupId("com.acme");
        model.setArtifactId(artifactId);
        model.setVersion("1.0.0-SNAPSHOT");
        MavenProject project = new MavenProject(model);
        project.setFile(base.resolve("pom.xml").toFile());
        ApiScopeMojo mojo = new ApiScopeMojo();
        mojo.project = project;
        mojo.classesDirectory = classes.toFile();
        mojo.excludesFile = base.resolve("japicmp-excludes.txt").toFile();
        mojo.outOfScope = "";
        mojo.baseline = "";
        return mojo;
    }
}
