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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The coordinates a pom names, with their lines, for the migration analysis (Vidocq/vidocq#1402). */
class PomCoordinatesTest {

    private static List<String> read(String pom) {
        PomCoordinates.Result result = PomCoordinates.read(pom);
        assertNull(result.problem(), result.problem());
        return result.coordinates().stream().map(c -> c.line() + " " + c.role() + " " + c.groupId() + ":"
                + c.artifactId() + (c.scope() == null ? "" : " " + c.scope())).toList();
    }

    @Test
    void theParentTheDependenciesAndThePluginsAreRead() {
        assertEquals(List.of("3 parent org.springframework.boot:spring-boot-starter-parent",
                "9 dependency org.springframework.boot:spring-boot-starter-web",
                "13 dependency org.postgresql:postgresql runtime",
                "20 plugin org.springframework.boot:spring-boot-maven-plugin",
                "24 plugin org.apache.maven.plugins:maven-compiler-plugin"), read("""
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.4.0</version>
                  </parent>
                  <dependencies>
                    <dependency>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-web</artifactId>
                    </dependency>
                    <dependency>
                      <groupId>org.postgresql</groupId>
                      <artifactId>postgresql</artifactId>
                      <scope>runtime</scope>
                    </dependency>
                  </dependencies>
                  <build><plugins>
                    <plugin>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-maven-plugin</artifactId>
                    </plugin>
                    <plugin>
                      <artifactId>maven-compiler-plugin</artifactId>
                    </plugin>
                  </plugins></build>
                </project>
                """));
    }

    @Test
    void aBomImportAndAPluginDependencyAreRead() {
        List<String> coordinates = read("""
                <project>
                  <dependencyManagement><dependencies>
                    <dependency>
                      <groupId>io.quarkus.platform</groupId>
                      <artifactId>quarkus-bom</artifactId>
                      <type>pom</type>
                      <scope>import</scope>
                    </dependency>
                  </dependencies></dependencyManagement>
                  <build><plugins><plugin>
                    <artifactId>some-plugin</artifactId>
                    <dependencies>
                      <dependency><groupId>x</groupId><artifactId>y</artifactId></dependency>
                    </dependencies>
                  </plugin></plugins></build>
                </project>
                """);
        assertTrue(coordinates.contains("3 dependency io.quarkus.platform:quarkus-bom import"), coordinates.toString());
        assertTrue(coordinates.contains("13 dependency x:y"), coordinates.toString());
    }

    @Test
    void aPropertyReferenceIsReplacedByTheValueTheSamePomGives() {
        assertEquals(List.of("6 dependency io.quarkus.platform:quarkus-bom import"), read("""
                <project>
                  <properties>
                    <quarkus.platform.group-id>io.quarkus.platform</quarkus.platform.group-id>
                    <bom>quarkus-bom</bom>
                  </properties>
                  <dependencyManagement><dependencies><dependency>
                    <groupId>${quarkus.platform.group-id}</groupId>
                    <artifactId>${bom}</artifactId><scope>import</scope>
                  </dependency></dependencies></dependencyManagement>
                </project>
                """));
    }

    @Test
    void aPropertyNoPomDefinesStaysAsWritten() {
        assertEquals(List.of("2 dependency ${g}:a"), read("""
                <project>
                <dependencies><dependency><groupId>${g}</groupId><artifactId>a</artifactId></dependency></dependencies>
                </project>
                """));
    }

    @Test
    void aMalformedPomIsAProblemWithItsLineAndKeepsWhatWasRead() {
        PomCoordinates.Result result = PomCoordinates.read("""
                <project>
                  <dependencies>
                    <dependency><groupId>a</groupId><artifactId>b</artifactId></dependency>
                    <dependency><groupId>c</groupId><artifactId>d
                  </dependencies>
                """);
        assertNotNull(result.problem());
        assertTrue(result.problemLine() >= 4, "line " + result.problemLine());
        assertEquals(1, result.coordinates().size());
    }

    @Test
    void anExternalEntityIsNeverRead() {
        PomCoordinates.Result result = PomCoordinates.read("""
                <?xml version="1.0"?>
                <!DOCTYPE project [<!ENTITY e SYSTEM "file:///etc/passwd">]>
                <project>
                  <dependencies><dependency><groupId>&e;</groupId><artifactId>a</artifactId></dependency></dependencies>
                </project>
                """);
        assertTrue(result.coordinates().stream().noneMatch(c -> c.groupId().contains("root:")));
    }

    @Test
    void anEmptyTextIsAProblemNotAnException() {
        assertNotNull(PomCoordinates.read("").problem());
    }
}
