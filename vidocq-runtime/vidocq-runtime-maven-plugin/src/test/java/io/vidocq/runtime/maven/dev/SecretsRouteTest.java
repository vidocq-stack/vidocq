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
package io.vidocq.runtime.maven.dev;

import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Build;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How the dev services' secrets of a test run reach its tests (BUG-20261219-42). */
class SecretsRouteTest {

    /** {@code vidocq-runtime-junit}, declared or brought by {@code vidocq-runtime-junit-mockito}, reads the file. */
    @Test
    void theTestsOfAProjectWithVidocqRuntimeJunitReadTheFileThemselves() {
        MavenProject declared = project();
        declared.getModel().addDependency(dependency("vidocq-runtime-junit"));
        MavenProject resolved = project();
        resolved.setArtifacts(Set.of(new DefaultArtifact("io.vidocq.runtime", "vidocq-runtime-junit-mockito", "1",
                "test", "jar", null, new DefaultArtifactHandler("jar"))));
        MavenProject other = project();
        Dependency lookalike = dependency("vidocq-runtime-junit");
        lookalike.setGroupId("com.acme");
        other.getModel().addDependency(lookalike);
        other.getModel().addDependency(dependency("vidocq-runtime-core"));

        assertSame(SecretsRoute.LISTENER, SecretsRoute.of(declared, _ -> { }));
        assertSame(SecretsRoute.LISTENER, SecretsRoute.of(resolved, _ -> { }));
        assertFalse(SecretsRoute.loadsSecrets(other));
        assertFalse(SecretsRoute.loadsSecrets(project()));
    }

    /** The option names the file, never its content; the listener's route warns of nothing. */
    @Test
    void eachRouteNamesTheFileInItsOwnProperty() {
        Path file = Path.of("target/secrets.properties");
        List<String> warnings = new ArrayList<>();
        SecretsRoute surefire = SecretsRoute.of(project(), warnings::add);

        assertEquals("-Dvidocq.dev.secrets-file=" + file.toAbsolutePath(), SecretsRoute.LISTENER.option(file));
        assertEquals("-Dsurefire.systemPropertiesFile=" + file.toAbsolutePath(), surefire.option(file));
        SecretsRoute.LISTENER.used();
        surefire.used();
        surefire.used();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("vidocq-runtime-junit is not on the test class path"),
                warnings.getFirst());
        assertTrue(warnings.getFirst().contains("target/surefire-reports/"), "BUG-20261219-54: " + warnings.getFirst());
    }

    /**
     * Surefire's {@code systemPropertiesFile}, and a {@code systemPropertyVariables} key that names a secret, global or
     * of an execution, take precedence over the dev services' secrets: the start says so.
     */
    @Test
    void whatTheSurefireOfTheProjectSetsOverTheSecretsIsReported() {
        Xpp3Dom global = new Xpp3Dom("configuration");
        global.addChild(element("systemPropertiesFile", "my.properties"));
        Xpp3Dom variables = new Xpp3Dom("systemPropertyVariables");
        variables.addChild(element("vidocq.pool.password", "mine"));
        variables.addChild(element("greeting", "hi"));
        Xpp3Dom execution = new Xpp3Dom("configuration");
        execution.addChild(variables);
        Plugin surefire = new Plugin();
        surefire.setArtifactId("maven-surefire-plugin");
        surefire.setConfiguration(global);
        PluginExecution it = new PluginExecution();
        it.setId("it");
        it.setConfiguration(execution);
        surefire.addExecution(it);
        Plugin compiler = new Plugin();
        compiler.setArtifactId("maven-compiler-plugin");
        compiler.setConfiguration(global);
        Plugin forked = new Plugin();
        forked.setGroupId("com.acme");
        forked.setArtifactId("maven-surefire-plugin");
        forked.setConfiguration(global);
        Plugin unconfigured = new Plugin();
        unconfigured.setArtifactId("maven-surefire-plugin");
        MavenProject project = project();
        project.getBuild().addPlugin(compiler);
        project.getBuild().addPlugin(forked);
        project.getBuild().addPlugin(surefire);
        project.getBuild().addPlugin(unconfigured);

        List<String> warnings = SecretsRoute.overrides(project);

        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("maven-surefire-plugin sets systemPropertiesFile"), warnings.get(0));
        assertEquals("maven-surefire-plugin sets vidocq.pool.password in systemPropertyVariables: the tests get that"
                + " value, not the dev service's.", warnings.get(1));
        assertEquals(List.of(), SecretsRoute.overrides(project()));
    }

    /** {@link TestServices#routed} hands the keys over as they are, its route aside. */
    @Test
    void routedServicesKeepTheirKeys() {
        List<String> calls = new ArrayList<>();
        TestServices services = new TestServices() {
            @Override
            public void prepare() {
                calls.add("prepare");
            }

            @Override
            public Map<String, String> keys() {
                return Map.of("k", "v");
            }

            @Override
            public void close() {
                calls.add("close");
            }
        };
        SecretsRoute route = SecretsRoute.surefire(_ -> { });

        TestServices routed = TestServices.routed(services, route);
        routed.prepare();
        routed.close();

        assertEquals(Map.of("k", "v"), routed.keys());
        assertSame(route, routed.secretsRoute());
        assertSame(SecretsRoute.LISTENER, services.secretsRoute());
        assertEquals(List.of("prepare", "close"), calls);
    }

    private static Xpp3Dom element(String name, String value) {
        Xpp3Dom element = new Xpp3Dom(name);
        element.setValue(value);
        return element;
    }

    private static Dependency dependency(String artifactId) {
        Dependency dependency = new Dependency();
        dependency.setGroupId("io.vidocq.runtime");
        dependency.setArtifactId(artifactId);
        dependency.setScope("test");
        return dependency;
    }

    private static MavenProject project() {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId("app");
        model.setVersion("1.0");
        model.setBuild(new Build());
        return new MavenProject(model);
    }
}
