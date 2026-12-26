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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The reader of the migration mapping table (Vidocq/vidocq#1402): the format, its errors, the shipped files. */
class MigrationTableTest {

    private static final String ROW =
            "dependency | org.springframework.boot:spring-boot-starter-web | all | CHANGE"
                    + " | migrating-from-spring-boot.adoc#starters | `rest-cassini` | the web starter";

    private static MigrationTable parse(String... lines) {
        return MigrationTable.parse("test", List.of(lines));
    }

    @Test
    void aRowHasSevenColumns() {
        MigrationRule rule = parse(ROW).rules().getFirst();
        assertEquals(MigrationKind.DEPENDENCY, rule.kind());
        assertEquals("org.springframework.boot:spring-boot-starter-web", rule.match());
        assertEquals(Set.of(), rule.servers());
        assertEquals(MigrationStatus.CHANGE, rule.status());
        assertEquals("migrating-from-spring-boot.adoc#starters", rule.see());
        assertEquals("`rest-cassini`", rule.vidocq());
        assertEquals("the web starter", rule.note());
    }

    @Test
    void theNoteMayBeLeftOut() {
        MigrationRule rule = parse(ROW.substring(0, ROW.lastIndexOf(" | "))).rules().getFirst();
        assertEquals("", rule.note());
        assertEquals("`rest-cassini`", rule.vidocq());
    }

    @Test
    void commentsAndBlankLinesAreIgnored() {
        MigrationTable table = parse("# a comment", "", "   ", ROW, "  # indented comment");
        assertEquals(1, table.rules().size());
    }

    @Test
    void theRulesKeepTheOrderOfTheFile() {
        MigrationTable table = parse(
                "feature | b | all | SAME | x.adoc#b | one",
                "feature | a | all | SAME | x.adoc#a | two");
        assertEquals(List.of("b", "a"), table.rules().stream().map(MigrationRule::match).toList());
    }

    @Test
    void everyKindIsKnownByItsName() {
        for (MigrationKind kind : MigrationKind.values()) {
            String name = kind.name().toLowerCase(java.util.Locale.ROOT);
            MigrationTable table = parse(name + " | m | all | SAME | x.adoc#a | v");
            assertEquals(kind, table.rules().getFirst().kind());
        }
        assertEquals(List.of("feature", "dependency", "import", "annotation", "config", "file"),
                java.util.Arrays.stream(MigrationKind.values()).map(MigrationKind::label).toList());
    }

    @Test
    void anUnknownKindNamesTheKnownOnesAndTheLine() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> parse("# header", "regex | m | all | SAME | x.adoc#a | v"));
        assertTrue(e.getMessage().contains("test:2"), e.getMessage());
        assertTrue(e.getMessage().contains("regex"), e.getMessage());
        assertTrue(e.getMessage().contains("feature, dependency, import, annotation, config, file"), e.getMessage());
    }

    @Test
    void theStatusNamesAreTheThreeOfTheGuides() {
        assertEquals(List.of("SAME", "CHANGE", "NONE_YET"),
                java.util.Arrays.stream(MigrationStatus.values()).map(Enum::name).toList());
        assertEquals(List.of("Same", "Change", "None yet"),
                java.util.Arrays.stream(MigrationStatus.values()).map(MigrationStatus::label).toList());
        for (MigrationStatus status : MigrationStatus.values()) {
            assertEquals(status, MigrationStatus.ofLabel(status.label()));
        }
    }

    @Test
    void anUnknownStatusIsAnError() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> parse("feature | m | all | MAYBE | x.adoc#a | v"));
        assertTrue(e.getMessage().contains("MAYBE"), e.getMessage());
        assertTrue(e.getMessage().contains("SAME, CHANGE, NONE_YET"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> MigrationStatus.ofLabel("Maybe"));
    }

    @Test
    void aRowWithTheWrongNumberOfColumnsIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> parse("feature | m | all | SAME | x.adoc#a"));
        assertThrows(IllegalArgumentException.class,
                () -> parse("feature | m | all | SAME | x.adoc#a | v | n | extra"));
        assertThrows(IllegalArgumentException.class, () -> parse("feature | m | all | SAME | x.adoc#a | "));
    }

    @Test
    void theAnchorNamesAPageAndAnId() {
        assertThrows(IllegalArgumentException.class, () -> parse("feature | m | all | SAME | di | v"));
        assertThrows(IllegalArgumentException.class, () -> parse("feature | m | all | SAME | x.adoc# | v"));
        parse("feature | m | all | SAME | migrating-from/wildfly.adoc#server-files | v");
    }

    @Test
    void theServersAreAllOrAListOfTheKnownOnes() {
        assertEquals(Set.of("wildfly", "glassfish"),
                parse("file | a.xml | wildfly,glassfish | CHANGE | x.adoc#a | v").rules().getFirst().servers());
        assertEquals(Set.of(), parse("file | a.xml | all | CHANGE | x.adoc#a | v").rules().getFirst().servers());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> parse("file | a.xml | tomcat | CHANGE | x.adoc#a | v"));
        assertTrue(e.getMessage().contains("tomcat"), e.getMessage());
        assertTrue(e.getMessage().contains("open-liberty, glassfish, wildfly"), e.getMessage());
    }

    @Test
    void aDuplicateRowIsAnErrorThatNamesBothLines() {
        String again = ROW.replace("CHANGE", "SAME");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> parse(ROW, "# between", again));
        assertTrue(e.getMessage().contains("test:3"), e.getMessage());
        assertTrue(e.getMessage().contains("line 1"), e.getMessage());
    }

    @Test
    void theSameMatchForAnotherKindOrAnotherServerIsNotADuplicate() {
        MigrationTable table = parse(
                "file | a | all | SAME | x.adoc#a | v",
                "config | a | all | SAME | x.adoc#a | v",
                "file | a | wildfly | SAME | x.adoc#a | v");
        assertEquals(3, table.rules().size());
    }

    @Test
    void aRuleAppliesToAServerWhenItIsForAllOrNamesIt() {
        MigrationTable table = parse(
                "file | all.xml | all | SAME | x.adoc#a | v",
                "file | w.xml | wildfly | SAME | x.adoc#a | v");
        MigrationRule all = table.rules().get(0);
        MigrationRule wildfly = table.rules().get(1);
        assertTrue(all.appliesTo("glassfish"));
        assertTrue(wildfly.appliesTo("wildfly"));
        assertFalse(wildfly.appliesTo("glassfish"));
    }

    @Test
    void theRulesCannotBeChanged() {
        MigrationTable table = parse(ROW);
        List<MigrationRule> rules = table.rules();
        Set<String> servers = rules.getFirst().servers();
        assertThrows(UnsupportedOperationException.class, rules::clear);
        assertThrows(UnsupportedOperationException.class, () -> servers.add("wildfly"));
    }

    // --- the shipped files

    @Test
    void theSourcesAreTheFiveRuntimesAndTheSharedPage() {
        assertEquals(List.of("spring-boot", "quarkus", "jakarta-ee-server", "open-liberty", "glassfish", "wildfly"),
                MigrationTable.sources());
    }

    @Test
    void everySourceLoadsAndHasRules() {
        for (String source : MigrationTable.sources()) {
            MigrationTable table = MigrationTable.of(source);
            assertEquals(source, table.source());
            assertFalse(table.rules().isEmpty(), source);
        }
    }

    @Test
    void anUnknownSourceIsAnErrorThatListsTheKnownOnes() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> MigrationTable.of("tomcat"));
        assertTrue(e.getMessage().contains("tomcat"), e.getMessage());
        assertTrue(e.getMessage().contains("spring-boot, quarkus, jakarta-ee-server, open-liberty, glassfish, wildfly"),
                e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> MigrationTable.of(null));
    }

    @Test
    void aServerReadsItsOwnRulesAndTheSharedOnes() {
        MigrationTable shared = MigrationTable.of("jakarta-ee-server");
        MigrationTable wildfly = MigrationTable.of("wildfly");
        MigrationTable liberty = MigrationTable.of("open-liberty");
        assertTrue(shared.rules().stream().allMatch(r -> r.servers().isEmpty()));
        assertTrue(wildfly.rules().containsAll(shared.rules()));
        assertTrue(wildfly.rules().stream().anyMatch(r -> r.servers().equals(Set.of("wildfly"))));
        assertTrue(wildfly.rules().stream().allMatch(r -> r.appliesTo("wildfly")));
        assertFalse(wildfly.rules().stream().anyMatch(r -> r.servers().equals(Set.of("open-liberty"))));
        assertTrue(liberty.rules().stream().anyMatch(r -> r.servers().equals(Set.of("open-liberty"))));
    }

    @Test
    void theShippedFilesHoldEveryKindOfRule() {
        for (String source : List.of("spring-boot", "quarkus")) {
            Set<MigrationKind> kinds = new java.util.HashSet<>();
            MigrationTable.of(source).rules().forEach(r -> kinds.add(r.kind()));
            assertEquals(Set.of(MigrationKind.values()), kinds, source);
        }
    }

    @Test
    void theShippedFilesMatchConfigurationFilesAndKeys() {
        List<MigrationRule> spring = MigrationTable.of("spring-boot").rules();
        assertTrue(spring.stream().anyMatch(r -> r.kind() == MigrationKind.CONFIG && r.match().equals("server.port")
                && r.vidocq().contains("vidocq.http.port")));
        assertTrue(spring.stream().anyMatch(r -> r.kind() == MigrationKind.FILE && r.match().equals("application.yml")
                && r.status() == MigrationStatus.CHANGE));
        List<MigrationRule> quarkus = MigrationTable.of("quarkus").rules();
        assertTrue(quarkus.stream().anyMatch(r -> r.kind() == MigrationKind.CONFIG
                && r.match().equals("quarkus.http.port")));
        assertTrue(quarkus.stream().anyMatch(r -> r.kind() == MigrationKind.FILE
                && r.match().equals("application.yaml") && r.status() == MigrationStatus.CHANGE));
    }
}
