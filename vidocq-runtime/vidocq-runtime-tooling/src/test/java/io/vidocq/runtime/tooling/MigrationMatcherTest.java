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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which rule fits what the analysis found (Vidocq/vidocq#1402): the most specific one wins, whatever the order of the
 * rows. An exact match beats a pattern, and among patterns the one with more literal characters beats the one with
 * fewer; a tie goes to the first row.
 */
class MigrationMatcherTest {

    private static String row(String kind, String match, String status, String vidocq) {
        return kind + " | " + match + " | all | " + status + " | x.adoc#a | " + vidocq;
    }

    private static MigrationMatcher matcher(String... rows) {
        return new MigrationMatcher(MigrationTable.parse("test", List.of(rows)));
    }

    private static String vidocq(Optional<MigrationRule> rule) {
        return rule.map(MigrationRule::vidocq).orElse("none");
    }

    /** The answer for the rows in every order, which must be the same. */
    private static String vidocqInEveryOrder(java.util.function.Function<MigrationMatcher, Optional<MigrationRule>> ask,
            String... rows) {
        List<String> shuffled = new ArrayList<>(List.of(rows));
        String first = null;
        for (int turn = 0; turn < rows.length; turn++) {
            Collections.rotate(shuffled, 1);
            String answer = vidocq(ask.apply(matcher(shuffled.toArray(String[]::new))));
            if (first == null) {
                first = answer;
            }
            assertEquals(first, answer, "order " + shuffled);
        }
        return first;
    }

    // --- configuration keys

    @Test
    void anExactKeyBeatsAPatternWhateverTheOrder() {
        String[] rows = {row("config", "server.*", "CHANGE", "pattern"), row("config", "server.port", "SAME", "exact")};
        assertEquals("exact", vidocqInEveryOrder(m -> m.config("server.port"), rows));
        assertEquals("pattern", vidocqInEveryOrder(m -> m.config("server.other"), rows));
    }

    @Test
    void theLongerLiteralPrefixBeatsTheShorterWhateverTheOrder() {
        String[] rows = {row("config", "quarkus.*", "CHANGE", "short"),
                row("config", "quarkus.http.cors.*", "NONE_YET", "long"),
                row("config", "quarkus.http.*", "SAME", "middle")};
        assertEquals("long", vidocqInEveryOrder(m -> m.config("quarkus.http.cors.origins"), rows));
        assertEquals("middle", vidocqInEveryOrder(m -> m.config("quarkus.http.other"), rows));
        assertEquals("short", vidocqInEveryOrder(m -> m.config("quarkus.native.x"), rows));
    }

    @Test
    void aTieGoesToTheFirstRow() {
        MigrationMatcher matcher = matcher(row("config", "a.*.c", "SAME", "first"), row("config", "a.b.*", "SAME",
                "second"));
        assertEquals("first", vidocq(matcher.config("a.b.c")));
    }

    @Test
    void aQuotedNameIsMatchedByTheStarBetweenQuotes() {
        MigrationMatcher matcher = matcher(row("config", "quarkus.datasource.\"*\".jdbc.url", "CHANGE", "named"),
                row("config", "quarkus.datasource.jdbc.url", "SAME", "default"));
        assertEquals("named", vidocq(matcher.config("quarkus.datasource.\"my-ds\".jdbc.url")));
        assertEquals("default", vidocq(matcher.config("quarkus.datasource.jdbc.url")));
        assertEquals("none", vidocq(matcher.config("quarkus.datasource.other.jdbc.url")));
    }

    @Test
    void aProfilePrefixIsLeftOutOfTheMatch() {
        MigrationMatcher matcher = matcher(row("config", "quarkus.http.port", "SAME", "port"));
        assertEquals("port", vidocq(matcher.config("%dev.quarkus.http.port")));
        assertEquals("port", vidocq(matcher.config("%test.quarkus.http.port")));
        assertEquals("none", vidocq(matcher.config("%dev.quarkus.http.host")));
    }

    @Test
    void aFeatureRowIsNeverMatched() {
        MigrationMatcher matcher = matcher(row("feature", "server.port", "SAME", "guide text"));
        assertEquals("none", vidocq(matcher.config("server.port")));
        assertEquals("none", vidocq(matcher.importOf("server.port")));
    }

    // --- dependencies

    @Test
    void aGroupIdMayHoldAStar() {
        MigrationMatcher matcher = matcher(row("dependency", "io.quarkus*:quarkus-maven-plugin", "CHANGE", "plugin"));
        assertEquals("plugin", vidocq(matcher.dependency("io.quarkus", "quarkus-maven-plugin")));
        assertEquals("plugin", vidocq(matcher.dependency("io.quarkus.platform", "quarkus-maven-plugin")));
        assertEquals("none", vidocq(matcher.dependency("org.acme", "quarkus-maven-plugin")));
        assertEquals("none", vidocq(matcher.dependency("io.quarkus", "other")));
    }

    @Test
    void anArtifactIdMayHoldAStarButAStarNeverCrossesTheColon() {
        MigrationMatcher matcher = matcher(row("dependency", "io.quarkus:quarkus-jdbc-*", "CHANGE", "jdbc"),
                row("dependency", "org.testcontainers:*", "CHANGE", "tc"));
        assertEquals("jdbc", vidocq(matcher.dependency("io.quarkus", "quarkus-jdbc-postgresql")));
        assertEquals("tc", vidocq(matcher.dependency("org.testcontainers", "postgresql")));
        assertEquals("none", vidocq(matcher.dependency("org.testcontainers.extra", "postgresql")));
    }

    @Test
    void anExactDependencyBeatsAPatternAndALongerPatternBeatsAShorterOne() {
        String[] rows = {row("dependency", "org.springframework.boot:*", "CHANGE", "any boot"),
                row("dependency", "org.springframework.boot:spring-boot-starter-*", "SAME", "starter"),
                row("dependency", "org.springframework.boot:spring-boot-starter-web", "NONE_YET", "web")};
        assertEquals("web", vidocqInEveryOrder(m -> m.dependency("org.springframework.boot", "spring-boot-starter-web"),
                rows));
        assertEquals("starter", vidocqInEveryOrder(
                m -> m.dependency("org.springframework.boot", "spring-boot-starter-jdbc"), rows));
        assertEquals("any boot", vidocqInEveryOrder(m -> m.dependency("org.springframework.boot", "spring-boot"),
                rows));
    }

    // --- imports and annotations

    @Test
    void anImportRuleIsAPrefixOnPackageBoundaries() {
        MigrationMatcher matcher = matcher(row("import", "org.hibernate", "CHANGE", "hibernate"));
        assertEquals("hibernate", vidocq(matcher.importOf("org.hibernate")));
        assertEquals("hibernate", vidocq(matcher.importOf("org.hibernate.Session")));
        assertEquals("hibernate", vidocq(matcher.importOf("org.hibernate.cfg.Configuration")));
        assertEquals("none", vidocq(matcher.importOf("org.hibernatefoo.Session")));
        assertEquals("none", vidocq(matcher.importOf("org")));
    }

    @Test
    void theLongestImportPrefixWinsWhateverTheOrder() {
        String[] rows = {row("import", "io.quarkus.arc", "CHANGE", "package"),
                row("import", "io.quarkus.arc.Arc", "NONE_YET", "class"),
                row("import", "io.quarkus", "SAME", "root")};
        assertEquals("class", vidocqInEveryOrder(m -> m.importOf("io.quarkus.arc.Arc"), rows));
        assertEquals("package", vidocqInEveryOrder(m -> m.importOf("io.quarkus.arc.Unremovable"), rows));
        assertEquals("root", vidocqInEveryOrder(m -> m.importOf("io.quarkus.runtime.Startup"), rows));
    }

    @Test
    void anAnnotationIsMatchedByItsQualifiedName() {
        MigrationMatcher matcher = matcher(row("annotation", "jakarta.ejb.Stateless", "CHANGE", "stateless"));
        assertEquals("stateless", vidocq(matcher.annotation("jakarta.ejb.Stateless")));
        assertEquals("none", vidocq(matcher.annotation("jakarta.ejb.Stateful")));
        assertEquals("none", vidocq(matcher.annotation("Stateless")));
    }

    // --- files

    @Test
    void aFileNameWithoutAFolderMatchesAtAnyDepth() {
        MigrationMatcher matcher = matcher(row("file", "server.xml", "CHANGE", "liberty"));
        assertEquals("liberty", vidocq(matcher.file("server.xml").map(MigrationMatcher.FileMatch::rule)));
        assertEquals("liberty", vidocq(matcher.file("src/main/liberty/config/server.xml")
                .map(MigrationMatcher.FileMatch::rule)));
        assertEquals("none", vidocq(matcher.file("src/main/liberty/config/my-server.xml")
                .map(MigrationMatcher.FileMatch::rule)));
    }

    @Test
    void aStarStaysInsideOneNameAndTwoStarsCrossFolders() {
        MigrationMatcher matcher = matcher(row("file", "application-*.yml", "CHANGE", "profile"),
                row("file", "configDropins/**", "CHANGE", "dropins"));
        assertEquals("profile", vidocq(matcher.file("src/main/resources/application-dev.yml")
                .map(MigrationMatcher.FileMatch::rule)));
        assertEquals("none", vidocq(matcher.file("application-dev/x.yml").map(MigrationMatcher.FileMatch::rule)));
        assertEquals("dropins", vidocq(matcher.file("config/configDropins/defaults/keystore.xml")
                .map(MigrationMatcher.FileMatch::rule)));
        assertEquals("none", vidocq(matcher.file("config/other/keystore.xml").map(MigrationMatcher.FileMatch::rule)));
    }

    @Test
    void aFolderPatternMatchesFromAnyFolderAndSaysWhereItStarted() {
        MigrationMatcher matcher = matcher(row("file", "src/main/resources/static/**", "CHANGE", "static"));
        MigrationMatcher.FileMatch match = matcher.file("web/src/main/resources/static/js/app.js").orElseThrow();
        assertEquals("static", match.rule().vidocq());
        assertEquals(1, match.matchedFrom());
        assertTrue(matcher.file("src/main/resources/static").isEmpty());
    }

    @Test
    void anExactFileNameBeatsAPatternWhateverTheOrder() {
        String[] rows = {row("file", "glassfish-*.xml", "CHANGE", "pattern"),
                row("file", "glassfish-ejb-jar.xml", "NONE_YET", "exact")};
        assertEquals("exact", vidocqInEveryOrder(m -> m.file("WEB-INF/glassfish-ejb-jar.xml")
                .map(MigrationMatcher.FileMatch::rule), rows));
        assertEquals("pattern", vidocqInEveryOrder(m -> m.file("WEB-INF/glassfish-web.xml")
                .map(MigrationMatcher.FileMatch::rule), rows));
    }

    // --- the shipped data

    @Test
    void theSpringBootDataIsReadByTheSameRules() {
        MigrationMatcher matcher = new MigrationMatcher(MigrationTable.of("spring-boot"));
        assertEquals(MigrationStatus.SAME, matcher.config("server.port").orElseThrow().status());
        assertEquals(MigrationStatus.CHANGE, matcher.config("server.servlet.context-path").orElseThrow().status());
        assertEquals(MigrationStatus.CHANGE, matcher.config("server.something.else").orElseThrow().status());
        assertEquals("server.*", matcher.config("server.something.else").orElseThrow().match());
        assertEquals(MigrationStatus.NONE_YET, matcher.config("management.endpoint.health.show-details")
                .orElseThrow().status());
        assertTrue(matcher.config("my.own.key").isEmpty());
    }

    @Test
    void theQuarkusDataKnowsNamedDataSourcesAndTheMavenPluginGroup() {
        MigrationMatcher matcher = new MigrationMatcher(MigrationTable.of("quarkus"));
        assertEquals("quarkus.datasource.\"*\".jdbc.url",
                matcher.config("quarkus.datasource.\"inventory\".jdbc.url").orElseThrow().match());
        assertEquals("quarkus.datasource.jdbc.url", matcher.config("quarkus.datasource.jdbc.url").orElseThrow().match());
        assertEquals("io.quarkus*:quarkus-maven-plugin",
                matcher.dependency("io.quarkus.platform", "quarkus-maven-plugin").orElseThrow().match());
        assertEquals("io.quarkus.arc.Arc", matcher.importOf("io.quarkus.arc.Arc").orElseThrow().match());
        assertEquals("io.quarkus.arc", matcher.importOf("io.quarkus.arc.Unremovable").orElseThrow().match());
        assertEquals("application.yaml", matcher.file("src/main/resources/application.yaml").orElseThrow().rule().match());
    }

    @Test
    void anApplicationServerSeesItsOwnRowsAndTheSharedOnes() {
        MigrationMatcher wildfly = new MigrationMatcher(MigrationTable.of("wildfly"));
        MigrationMatcher liberty = new MigrationMatcher(MigrationTable.of("open-liberty"));
        assertTrue(wildfly.file("WEB-INF/jboss-web.xml").isPresent());
        assertTrue(liberty.file("WEB-INF/jboss-web.xml").isEmpty());
        assertTrue(liberty.file("src/main/liberty/config/server.xml").isPresent());
        assertTrue(wildfly.importOf("jakarta.ejb.Stateless").isPresent());
        assertTrue(liberty.importOf("jakarta.ejb.Stateless").isPresent());
    }
}
