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
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The module path of the libraries reaches a test JVM that Surefire starts on the class path, through
 * {@code @{argLine}}, and only there (BUG-20261219-60).
 */
class TestModulePathTest {

    private static Plugin surefire(Xpp3Dom configuration) {
        Plugin plugin = new Plugin();
        plugin.setGroupId("org.apache.maven.plugins");
        plugin.setArtifactId("maven-surefire-plugin");
        plugin.setConfiguration(configuration);
        return plugin;
    }

    private static Xpp3Dom configuration(String name, String value) {
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom child = new Xpp3Dom(name);
        child.setValue(value);
        configuration.addChild(child);
        return configuration;
    }

    private static Properties properties(String... keyValues) {
        Properties properties = new Properties();
        for (int i = 0; i < keyValues.length; i += 2) {
            properties.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return properties;
    }

    private static Artifact artifact(String artifactId, String scope) {
        Artifact artifact = new DefaultArtifact("org.dep", artifactId, "1.0", scope, "jar", "",
                new DefaultArtifactHandler("jar"));
        artifact.setFile(new File("/m2/" + artifactId + ".jar"));
        return artifact;
    }

    @Test
    void thePropertyTheParentSetsPutsTheTestsOnTheClassPath() {
        assertTrue(TestModulePath.onTheClassPath(surefire(null), properties(),
                properties("surefire.useModulePath", "false")));
    }

    @Test
    void withoutTheSwitchSurefireRunsOnTheModulePath() {
        assertFalse(TestModulePath.onTheClassPath(null, properties(), properties()));
        assertFalse(TestModulePath.onTheClassPath(surefire(null), properties(), properties()));
    }

    @Test
    void theCommandLineWinsOverTheProperty() {
        assertFalse(TestModulePath.onTheClassPath(surefire(null), properties("surefire.useModulePath", "true"),
                properties("surefire.useModulePath", "false")));
    }

    @Test
    void theConfigurationWinsOverTheProperties() {
        assertFalse(TestModulePath.onTheClassPath(surefire(configuration("useModulePath", "true")),
                properties("surefire.useModulePath", "false"), properties("surefire.useModulePath", "false")));
        assertTrue(TestModulePath.onTheClassPath(surefire(configuration("useModulePath", " false ")),
                properties(), properties()));
    }

    @Test
    void anExpressionInTheConfigurationIsReadFromTheProperties() {
        assertTrue(TestModulePath.onTheClassPath(surefire(configuration("useModulePath", "${tests.modules}")),
                properties(), properties("tests.modules", "false")));
    }

    /** The configuration of Surefire's test execution comes before the plugin's, as Maven merges them. */
    @Test
    void theTestExecutionComesFirst() {
        Plugin plugin = surefire(configuration("useModulePath", "true"));
        PluginExecution other = new PluginExecution();
        other.setId("other");
        other.setConfiguration(configuration("useModulePath", "true"));
        PluginExecution test = new PluginExecution();
        test.setId("default-test");
        test.setConfiguration(configuration("useModulePath", "false"));
        plugin.addExecution(other);
        plugin.addExecution(test);

        assertTrue(TestModulePath.onTheClassPath(plugin, properties(), properties()));
    }

    @Test
    void anArgLineWithTheLateReplacementCarriesTheModulePath() {
        assertNull(TestModulePath.blocked(surefire(configuration("argLine", "@{argLine} -javaagent:m.jar")),
                properties()));
        assertNull(TestModulePath.blocked(surefire(null), properties()));
    }

    @Test
    void anArgLineWithoutTheLateReplacementIsNamed() {
        String blocked = TestModulePath.blocked(surefire(configuration("argLine", "-Xmx1g")), properties());

        assertNotNull(blocked);
        assertTrue(blocked.contains("@{argLine}"), blocked);
    }

    @Test
    void anArgLineOnTheCommandLineIsNamed() {
        String blocked = TestModulePath.blocked(surefire(null), properties("argLine", "-Xmx1g"));

        assertNotNull(blocked);
        assertTrue(blocked.contains("-DargLine"), blocked);
    }

    /** JaCoCo's agent, or what the project set, stays first; the module path follows, once. */
    @Test
    void theModulePathFollowsTheArgLineOnce() {
        String once = TestModulePath.argLine("-javaagent:jacoco.jar=destfile=x", "/m2/a.jar:/m2/b.jar");

        assertEquals("-javaagent:jacoco.jar=destfile=x --module-path /m2/a.jar:/m2/b.jar --add-modules ALL-MODULE-PATH",
                once);
        assertEquals(once, TestModulePath.argLine(once, "/m2/a.jar:/m2/b.jar"));
        assertEquals("--module-path /m2/a.jar --add-modules ALL-MODULE-PATH", TestModulePath.argLine(null, "/m2/a.jar"));
        assertEquals("--module-path /m2/a.jar --add-modules ALL-MODULE-PATH", TestModulePath.argLine(" ", "/m2/a.jar"));
    }

    @Test
    void aModulePathWithABlankIsQuoted() {
        assertEquals("--module-path \"/My Projects/a.jar\" --add-modules ALL-MODULE-PATH",
                TestModulePath.argLine("", "/My Projects/a.jar"));
    }

    @Test
    void theLibrariesLeaveTheClassPathAfterWhatTheProjectExcludes() {
        List<Artifact> artifacts = List.of(artifact("core", Artifact.SCOPE_COMPILE),
                artifact("postgresql", Artifact.SCOPE_RUNTIME), artifact("junit", Artifact.SCOPE_TEST),
                artifact("servlet-api", Artifact.SCOPE_PROVIDED));

        assertEquals("org.dep:core,org.dep:postgresql", TestModulePath.excludes(null, artifacts));
        assertEquals("org.other:x,org.dep:core,org.dep:postgresql",
                TestModulePath.excludes("org.other:x, ,org.dep:core", artifacts));
    }

    /** A test-scoped artifact of the same coordinates, a test jar for one, keeps the library on the class path. */
    @Test
    void aLibraryATestArtifactSharesStays() {
        Artifact tests = new DefaultArtifact("org.dep", "core", "1.0", Artifact.SCOPE_TEST, "jar", "tests",
                new DefaultArtifactHandler("jar"));
        tests.setFile(new File("/m2/core-tests.jar"));

        assertEquals("", TestModulePath.excludes(null, List.of(artifact("core", Artifact.SCOPE_COMPILE), tests)));
    }

    @Test
    void excludesTheProjectConfiguresAreSeen() {
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom excludes = new Xpp3Dom("classpathDependencyExcludes");
        Xpp3Dom one = new Xpp3Dom("classpathDependencyExclude");
        one.setValue("org.dep:core");
        excludes.addChild(one);
        configuration.addChild(excludes);

        assertTrue(TestModulePath.excludesConfigured(surefire(configuration)));
        assertFalse(TestModulePath.excludesConfigured(surefire(new Xpp3Dom("configuration"))));
        assertFalse(TestModulePath.excludesConfigured(null));
    }
}
