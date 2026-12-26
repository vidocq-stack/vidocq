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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The source runtime a project comes from, found in the project itself (Vidocq/vidocq#1402). */
class MigrationDetectionTest {

    @TempDir
    Path project;

    private void write(String name, String content) throws IOException {
        Path file = project.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static String pom(String body) {
        return "<project>\n" + body + "\n</project>\n";
    }

    private static String dependency(String group, String artifact, String scope) {
        return "<dependency><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId>"
                + (scope == null ? "" : "<scope>" + scope + "</scope>") + "</dependency>";
    }

    private static String dependencies(String... dependencies) {
        return "<dependencies>" + String.join("", dependencies) + "</dependencies>";
    }

    @Test
    void aSpringBootParentIsSpringBoot() throws IOException {
        write("pom.xml", pom("<parent><groupId>org.springframework.boot</groupId>"
                + "<artifactId>spring-boot-starter-parent</artifactId></parent>"));
        assertEquals("spring-boot", MigrationAnalyzer.detect(project));
    }

    @Test
    void aSpringBootDependencyIsSpringBoot() throws IOException {
        write("pom.xml", pom(dependencies(dependency("org.springframework.boot", "spring-boot-starter-web", null))));
        assertEquals("spring-boot", MigrationAnalyzer.detect(project));
    }

    @Test
    void aQuarkusBomWhoseGroupIsAPropertyIsQuarkus() throws IOException {
        write("pom.xml", pom("<properties><quarkus.platform.group-id>io.quarkus.platform</quarkus.platform.group-id>"
                + "</properties><dependencyManagement>" + dependencies(
                        dependency("${quarkus.platform.group-id}", "quarkus-bom", "import")) + "</dependencyManagement>"));
        assertEquals("quarkus", MigrationAnalyzer.detect(project));
    }

    @Test
    void aQuarkusPluginIsQuarkus() throws IOException {
        write("pom.xml", pom("<build><plugins><plugin><groupId>io.quarkus</groupId>"
                + "<artifactId>quarkus-maven-plugin</artifactId></plugin></plugins></build>"));
        assertEquals("quarkus", MigrationAnalyzer.detect(project));
    }

    @Test
    void aProvidedJakartaApiIsTheSharedServerSource() throws IOException {
        write("pom.xml", pom(dependencies(dependency("jakarta.platform", "jakarta.jakartaee-api", "provided"))));
        assertEquals("jakarta-ee-server", MigrationAnalyzer.detect(project));
    }

    @Test
    void aProvidedJavaxApiIsTheSharedServerSource() throws IOException {
        write("pom.xml", pom(dependencies(dependency("javax", "javaee-api", "provided"))));
        assertEquals("jakarta-ee-server", MigrationAnalyzer.detect(project));
    }

    @Test
    void aJakartaApiThatIsNotProvidedIsNoSignal() throws IOException {
        write("pom.xml", pom(dependencies(dependency("jakarta.platform", "jakarta.jakartaee-api", null))));
        assertThrows(IllegalArgumentException.class, () -> MigrationAnalyzer.detect(project));
    }

    @Test
    void aServerDescriptorPicksTheServer() throws IOException {
        write("pom.xml", pom(dependencies(dependency("jakarta.platform", "jakarta.jakartaee-api", "provided"))));
        write("src/main/liberty/config/server.xml", "<server/>");
        assertEquals("open-liberty", MigrationAnalyzer.detect(project));
    }

    @Test
    void wildflyIsFoundByItsDescriptors() throws IOException {
        write("src/main/webapp/WEB-INF/jboss-web.xml", "<jboss-web/>");
        assertEquals("wildfly", MigrationAnalyzer.detect(project));
    }

    @Test
    void wildflyIsFoundByItsMavenPlugin() throws IOException {
        write("pom.xml", pom("<build><plugins><plugin><groupId>org.wildfly.plugins</groupId>"
                + "<artifactId>wildfly-maven-plugin</artifactId></plugin></plugins></build>"));
        assertEquals("wildfly", MigrationAnalyzer.detect(project));
    }

    @Test
    void glassfishIsFoundByItsDescriptor() throws IOException {
        write("src/main/webapp/WEB-INF/glassfish-web.xml", "<glassfish-web-app/>");
        assertEquals("glassfish", MigrationAnalyzer.detect(project));
    }

    @Test
    void springBootWinsOverAProvidedJakartaApi() throws IOException {
        write("pom.xml", pom("<parent><groupId>org.springframework.boot</groupId>"
                + "<artifactId>spring-boot-starter-parent</artifactId></parent>"
                + dependencies(dependency("jakarta.servlet", "jakarta.servlet-api", "provided"))));
        assertEquals("spring-boot", MigrationAnalyzer.detect(project));
    }

    @Test
    void springBootAndQuarkusTogetherAreAmbiguous() throws IOException {
        write("pom.xml", pom(dependencies(dependency("org.springframework.boot", "spring-boot-starter-web", null),
                dependency("io.quarkus", "quarkus-arc", null))));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MigrationAnalyzer.detect(project));
        assertTrue(e.getMessage().contains("spring-boot") && e.getMessage().contains("quarkus"), e.getMessage());
        assertTrue(e.getMessage().contains("ambiguous"), e.getMessage());
        for (String source : MigrationTable.sources()) {
            assertTrue(e.getMessage().contains(source), source + " in " + e.getMessage());
        }
    }

    @Test
    void twoServersTogetherAreAmbiguous() throws IOException {
        write("src/main/webapp/WEB-INF/jboss-web.xml", "<jboss-web/>");
        write("src/main/webapp/WEB-INF/glassfish-web.xml", "<glassfish-web-app/>");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MigrationAnalyzer.detect(project));
        assertTrue(e.getMessage().contains("ambiguous"), e.getMessage());
    }

    @Test
    void aProjectWithNoSignalNamesTheSourcesToPass() throws IOException {
        write("pom.xml", pom(dependencies(dependency("org.acme", "lib", null))));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MigrationAnalyzer.detect(project));
        assertTrue(e.getMessage().contains("cannot tell"), e.getMessage());
        for (String source : MigrationTable.sources()) {
            assertTrue(e.getMessage().contains(source), source + " in " + e.getMessage());
        }
    }

    @Test
    void anEmptyDirectoryHasNoSignal() {
        assertThrows(IllegalArgumentException.class, () -> MigrationAnalyzer.detect(project));
    }

    @Test
    void aGradleProjectIsRecognisedByItsImportsWhenItsBuildIsNotRead() throws IOException {
        write("build.gradle", "plugins { id 'org.springframework.boot' }");
        write("src/main/java/demo/App.java", """
                package demo;
                import org.springframework.boot.SpringApplication;
                class App {}
                """);
        assertEquals("spring-boot", MigrationAnalyzer.detect(project));
    }

    @Test
    void theSourceGivenIsUsedAndTheReportSaysItWasNotDetected() throws IOException {
        write("pom.xml", pom(dependencies(dependency("org.springframework.boot", "spring-boot-starter-web", null))));
        MigrationReport report = MigrationAnalyzer.analyze(project, "quarkus");
        assertEquals("quarkus", report.source());
        assertEquals(false, report.detected());
        assertEquals(true, MigrationAnalyzer.analyze(project, null).detected());
        assertEquals("spring-boot", MigrationAnalyzer.analyze(project, null).source());
    }

    @Test
    void anUnknownSourceIsRefusedWithTheKnownOnes() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MigrationAnalyzer.analyze(project, "tomcat"));
        assertTrue(e.getMessage().contains("tomcat") && e.getMessage().contains("spring-boot"), e.getMessage());
    }

    @Test
    void aDirectoryThatDoesNotExistIsRefused() {
        Path missing = project.resolve("nope");
        assertThrows(IllegalArgumentException.class, () -> MigrationAnalyzer.analyze(missing, null));
        assertThrows(IllegalArgumentException.class, () -> MigrationAnalyzer.detect(missing));
    }
}
