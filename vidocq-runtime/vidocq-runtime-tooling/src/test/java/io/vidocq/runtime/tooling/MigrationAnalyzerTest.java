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
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What the analysis reads in a project, and what it never touches (Vidocq/vidocq#1402). */
class MigrationAnalyzerTest {

    private static final String SPRING_POM = """
            <project>
              <parent>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-starter-parent</artifactId>
              </parent>
              <dependencies>
                <dependency>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-validation</artifactId>
                </dependency>
                <dependency>
                  <groupId>com.acme</groupId>
                  <artifactId>acme-lib</artifactId>
                </dependency>
              </dependencies>
            </project>
            """;

    @TempDir
    Path project;

    private Path write(String name, String content) throws IOException {
        Path file = project.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    private static List<String> lines(MigrationReport report) {
        return report.findings().stream()
                .map(f -> f.file() + ":" + f.line() + " " + f.status() + " " + f.what()).toList();
    }

    private static List<String> notes(MigrationReport report) {
        return report.notes().stream().map(n -> n.file() + ":" + n.line() + " " + n.message()).toList();
    }

    private MigrationReport spring() {
        return MigrationAnalyzer.analyze(project, "spring-boot");
    }

    // --- poms

    @Test
    void aPomGivesItsParentAndItsDependenciesWithTheirLines() throws IOException {
        write("pom.xml", SPRING_POM);
        MigrationReport report = spring();
        assertEquals(List.of(
                "pom.xml:2 CHANGE parent org.springframework.boot:spring-boot-starter-parent",
                "pom.xml:7 NONE_YET dependency org.springframework.boot:spring-boot-starter-validation"), lines(report));
        assertEquals(List.of("com.acme:acme-lib"), report.unknownDependencies());
        assertEquals("None yet (Vidocq/vidocq#64)", report.findings().get(1).counterpart());
        assertEquals("migrating-from-spring-boot.adoc#starters", report.findings().get(1).see());
        assertEquals(MigrationKind.DEPENDENCY, report.findings().get(1).kind());
    }

    @Test
    void everyPomOfAMultiModuleProjectIsRead() throws IOException {
        write("pom.xml", SPRING_POM);
        write("service/pom.xml", SPRING_POM);
        assertEquals(List.of(
                "pom.xml:2 CHANGE parent org.springframework.boot:spring-boot-starter-parent",
                "pom.xml:7 NONE_YET dependency org.springframework.boot:spring-boot-starter-validation",
                "service/pom.xml:2 CHANGE parent org.springframework.boot:spring-boot-starter-parent",
                "service/pom.xml:7 NONE_YET dependency org.springframework.boot:spring-boot-starter-validation"),
                lines(spring()));
    }

    @Test
    void aMalformedPomIsANoteAndTheRestIsStillRead() throws IOException {
        write("pom.xml", "<project><dependencies><dependency>");
        write("src/main/resources/application.properties", "server.port=1\n");
        MigrationReport report = spring();
        assertEquals(1, report.notes().size());
        assertEquals("pom.xml", report.notes().getFirst().file());
        assertTrue(report.notes().getFirst().message().startsWith("cannot be read: "), notes(report).toString());
        assertTrue(lines(report).contains("src/main/resources/application.properties:1 SAME key server.port"));
    }

    @Test
    void aGradleBuildIsOneNoteAndNoCrash() throws IOException {
        write("build.gradle", "plugins { id 'java' }\n");
        write("settings.gradle.kts", "rootProject.name = \"x\"\n");
        MigrationReport report = spring();
        assertEquals(List.of("build.gradle:0 unsupported file: a Gradle build is not read, only Maven poms",
                "settings.gradle.kts:0 unsupported file: a Gradle build is not read, only Maven poms"), notes(report));
        assertEquals(List.of(), lines(report));
    }

    // --- Java

    @Test
    void importsAndAnnotationsAreFoundWhereTheyAreWrittenAndNotInCommentsOrStrings() throws IOException {
        write("src/main/java/demo/Api.java", """
                package demo;

                import org.springframework.web.bind.annotation.*;
                import org.springframework.stereotype.Service;
                import org.springframework.web.client.RestTemplate;
                import java.util.List;

                // @Service in a comment is not counted
                @RestController
                @Service
                class Api {
                    String s = "@Service";
                }
                """);
        assertEquals(List.of(
                "src/main/java/demo/Api.java:5 CHANGE import org.springframework.web.client.RestTemplate",
                "src/main/java/demo/Api.java:9 SAME annotation @org.springframework.web.bind.annotation.RestController",
                "src/main/java/demo/Api.java:10 SAME annotation @org.springframework.stereotype.Service"),
                lines(spring()));
    }

    @Test
    void aFullyQualifiedAnnotationAndAWildcardImportCount() throws IOException {
        write("src/main/java/demo/A.java", """
                package demo;
                import org.hibernate.*;
                @org.springframework.stereotype.Component
                class A {}
                """);
        assertEquals(List.of("src/main/java/demo/A.java:2 CHANGE import org.hibernate.*",
                "src/main/java/demo/A.java:3 SAME annotation @org.springframework.stereotype.Component"),
                lines(spring()));
    }

    @Test
    void testSourcesAreReadAndOtherFoldersAreNot() throws IOException {
        String source = "package demo;\nimport org.springframework.web.client.RestTemplate;\nclass T {}\n";
        write("src/test/java/demo/T.java", source);
        write("src/other/java/demo/O.java", source);
        write("src/main/java/demo/package-info.java", "package demo;\n");
        assertEquals(List.of("src/test/java/demo/T.java:2 CHANGE import org.springframework.web.client.RestTemplate"),
                lines(spring()));
    }

    @Test
    void aSourceThatIsNotTextIsANoteNotAnException() throws IOException {
        Files.createDirectories(project.resolve("src/main/java"));
        Files.write(project.resolve("src/main/java/Bad.java"), new byte[] {(byte) 0xFF, (byte) 0xFE, 0, 1});
        MigrationReport report = spring();
        assertEquals(List.of("src/main/java/Bad.java:0 skipped: not valid UTF-8 text"), notes(report));
        assertEquals(1, report.summary().filesSkipped());
    }

    // --- configuration

    @Test
    void aPropertiesFileIsOneFindingAndOneFindingPerKnownKey() throws IOException {
        write("src/main/resources/application.properties", """
                server.port=8081
                # a comment
                my.key=1
                spring.jpa.hibernate.ddl-auto=update
                """);
        MigrationReport report = spring();
        assertEquals(List.of(
                "src/main/resources/application.properties:0 SAME file application.properties",
                "src/main/resources/application.properties:1 SAME key server.port",
                "src/main/resources/application.properties:4 CHANGE key spring.jpa.hibernate.ddl-auto"),
                lines(report));
        assertEquals(List.of("my.key"), report.unknownKeys());
    }

    @Test
    void aProfileFileAndTheMicroProfileConfigFileAreRead() throws IOException {
        write("src/main/resources/application-dev.properties", "server.port=1\n");
        write("src/main/resources/META-INF/microprofile-config.properties", "server.address=x\n");
        List<String> lines = lines(spring());
        assertTrue(lines.contains("src/main/resources/application-dev.properties:1 SAME key server.port"), lines.toString());
        assertTrue(lines.contains("src/main/resources/META-INF/microprofile-config.properties:1 SAME key server.address"),
                lines.toString());
        assertTrue(lines.contains("src/main/resources/application-dev.properties:0 CHANGE file application-dev.properties"),
                lines.toString());
    }

    @Test
    void aYamlFileIsOneFindingItsKeysAreFindingsAndWhatItDoesNotReadIsNoted() throws IOException {
        write("src/main/resources/application.yml", """
                server:
                  port: 8080
                spring:
                  datasource:
                    url: jdbc:x
                ---
                spring:
                  config:
                    activate:
                      on-profile: dev
                a:
                  - name: x
                """);
        MigrationReport report = spring();
        assertEquals(List.of(
                "src/main/resources/application.yml:0 CHANGE file application.yml",
                "src/main/resources/application.yml:2 SAME key server.port",
                "src/main/resources/application.yml:5 SAME key spring.datasource.url",
                "src/main/resources/application.yml:6 CHANGE YAML document 2"), lines(report));
        assertEquals(List.of("src/main/resources/application.yml:12 not read: list of mappings"), notes(report));
        assertEquals(List.of("spring.config.activate.on-profile"), report.unknownKeys());
    }

    @Test
    void anUnreadableYamlConstructIsANoteWithItsLineAndTheRestIsRead() throws IOException {
        write("src/main/resources/application.yaml", "base: &b\n  x: 1\nserver:\n  port: 1\n");
        MigrationReport report = spring();
        assertEquals(List.of("src/main/resources/application.yaml:1 cannot be read: anchor"), notes(report));
        assertTrue(lines(report).contains("src/main/resources/application.yaml:4 SAME key server.port"), lines(report)
                .toString());
    }

    @Test
    void aQuarkusProfilePrefixAndANamedDataSourceAreMatched() throws IOException {
        write("src/main/resources/application.properties", """
                %dev.quarkus.http.port=1
                quarkus.datasource."inventory".jdbc.url=jdbc:x
                """);
        List<String> lines = lines(MigrationAnalyzer.analyze(project, "quarkus"));
        assertTrue(lines.contains("src/main/resources/application.properties:1 SAME key %dev.quarkus.http.port"),
                lines.toString());
        assertTrue(lines.contains(
                "src/main/resources/application.properties:2 CHANGE key quarkus.datasource.\"inventory\".jdbc.url"),
                lines.toString());
    }

    // --- descriptors and files

    @Test
    void aDescriptorIsAFileLevelFinding() throws IOException {
        write("src/main/liberty/config/server.xml", "<server/>");
        write("src/main/webapp/WEB-INF/jboss-web.xml", "<jboss-web/>");
        assertEquals(List.of("src/main/liberty/config/server.xml:0 CHANGE file server.xml"),
                lines(MigrationAnalyzer.analyze(project, "open-liberty")));
        assertEquals(List.of("src/main/webapp/WEB-INF/jboss-web.xml:0 CHANGE file jboss-web.xml"),
                lines(MigrationAnalyzer.analyze(project, "wildfly")));
    }

    @Test
    void aFolderRuleIsOneFindingForTheFolder() throws IOException {
        write("src/main/resources/static/index.html", "x");
        write("src/main/resources/static/js/app.js", "x");
        assertEquals(List.of("src/main/resources/static:0 CHANGE files under src/main/resources/static (2 files)"),
                lines(spring()));
    }

    @Test
    void aServerProjectWithJakartaImportsHasABlockerAndAChange() throws IOException {
        write("src/main/java/demo/Bean.java", """
                package demo;
                import jakarta.ejb.Stateless;
                @Stateless
                class Bean {}
                """);
        assertEquals(List.of("src/main/java/demo/Bean.java:2 NONE_YET import jakarta.ejb.Stateless",
                "src/main/java/demo/Bean.java:3 CHANGE annotation @jakarta.ejb.Stateless"),
                lines(MigrationAnalyzer.analyze(project, "jakarta-ee-server")));
    }

    // --- safety

    @Test
    void whatIsBuiltOrVersionedIsNotRead() throws IOException {
        String properties = "server.port=1\n";
        write("target/classes/application.properties", properties);
        write("build/resources/application.properties", properties);
        write("node_modules/x/application.properties", properties);
        write(".git/application.properties", properties);
        write("src/main/resources/application.properties", properties);
        assertEquals(List.of("src/main/resources/application.properties:0 SAME file application.properties",
                "src/main/resources/application.properties:1 SAME key server.port"), lines(spring()));
    }

    @Test
    void aSymbolicLinkIsNeverFollowed(@TempDir Path outside) throws IOException {
        Files.writeString(outside.resolve("application.properties"), "secret.key=1\nserver.port=9\n");
        Files.createDirectories(outside.resolve("dir"));
        Files.writeString(outside.resolve("dir/application.properties"), "secret.dir=1\n");
        Files.createDirectories(project.resolve("src/main/resources"));
        try {
            Files.createSymbolicLink(project.resolve("src/main/resources/application.properties"),
                    outside.resolve("application.properties"));
            Files.createSymbolicLink(project.resolve("linked"), outside.resolve("dir"));
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "symbolic links are not available: " + e);
        }
        MigrationReport report = spring();
        assertEquals(List.of(), lines(report));
        assertEquals(List.of("linked:0 skipped: symbolic link, not followed",
                "src/main/resources/application.properties:0 skipped: symbolic link, not followed"), notes(report));
        assertEquals(List.of(), report.unknownKeys());
    }

    @Test
    void aProjectDirectoryThatIsALinkIsResolvedFirst(@TempDir Path elsewhere) throws IOException {
        write("src/main/resources/application.properties", "server.port=1\n");
        Path link = elsewhere.resolve("link");
        try {
            Files.createSymbolicLink(link, project);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "symbolic links are not available: " + e);
        }
        assertEquals(lines(spring()), lines(MigrationAnalyzer.analyze(link, "spring-boot")));
    }

    @Test
    void aFileOverTheLimitIsSkippedWithANote() throws IOException {
        Path big = write("src/main/resources/application.properties", "server.port=1\n");
        try (var out = Files.newOutputStream(big)) {
            byte[] chunk = new byte[1 << 20];
            java.util.Arrays.fill(chunk, (byte) 'x');
            for (int i = 0; i < 3; i++) {
                out.write(chunk);
            }
        }
        MigrationReport report = spring();
        assertEquals(List.of("src/main/resources/application.properties:0 SAME file application.properties"),
                lines(report));
        assertEquals(List.of("src/main/resources/application.properties:0 skipped: too large (3145728 bytes,"
                + " the limit is 2097152)"), notes(report));
        assertEquals(1, report.summary().filesSkipped());
    }

    @Test
    void theAnalysisChangesNothing() throws IOException {
        write("pom.xml", SPRING_POM);
        write("src/main/java/demo/Api.java", "package demo;\nimport org.hibernate.*;\n");
        write("src/main/resources/application.yml", "server:\n  port: 1\n");
        List<String> before = snapshot();
        MigrationAnalyzer.analyze(project, null);
        MigrationAnalyzer.detect(project);
        assertEquals(before, snapshot());
    }

    @Test
    void theSameProjectGivesTheSameText() throws IOException {
        write("pom.xml", SPRING_POM);
        write("src/main/java/demo/Api.java", "package demo;\nimport org.hibernate.*;\n");
        write("src/main/resources/application.yml", "server:\n  port: 1\n");
        assertEquals(MigrationAnalyzer.analyze(project, null).toText(), MigrationAnalyzer.analyze(project, null).toText());
    }

    private List<String> snapshot() throws IOException {
        List<String> entries = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(project)) {
            for (Path path : walk.sorted().toList()) {
                entries.add(project.relativize(path) + " " + Files.getLastModifiedTime(path)
                        + (Files.isRegularFile(path) ? " " + Files.size(path) : ""));
            }
        }
        return entries;
    }
}
