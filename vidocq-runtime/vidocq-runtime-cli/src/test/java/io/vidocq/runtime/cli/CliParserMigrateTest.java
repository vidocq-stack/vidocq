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
package io.vidocq.runtime.cli;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Vidocq/vidocq#1402: {@code vidocq migrate analyze [<dir>] [--from <source>] [--fail-on-blockers]}. */
class CliParserMigrateTest {

    private static Command.Migrate.Analyze analyze(String... args) {
        return assertInstanceOf(Command.Migrate.Analyze.class, CliParser.parse(args));
    }

    @Test
    void withoutArgumentsItAnalysesTheCurrentDirectoryAndFindsTheSource() {
        Command.Migrate.Analyze c = analyze("migrate", "analyze");

        assertNull(c.directory());
        assertNull(c.from());
        assertFalse(c.failOnBlockers());
    }

    @Test
    void itTakesTheDirectoryTheSourceAndTheBlockerSwitch() {
        Command.Migrate.Analyze c = analyze("migrate", "analyze", "legacy", "--from", "quarkus", "--fail-on-blockers");

        assertEquals(Path.of("legacy"), c.directory());
        assertEquals("quarkus", c.from());
        assertTrue(c.failOnBlockers());
    }

    @Test
    void theOptionsComeBeforeOrAfterTheDirectory() {
        Command.Migrate.Analyze c = analyze("migrate", "analyze", "--fail-on-blockers", "--from", "wildfly", "app");

        assertEquals(Path.of("app"), c.directory());
        assertEquals("wildfly", c.from());
        assertTrue(c.failOnBlockers());
    }

    /** A usage error exits with 2, not 1: 1 is what {@code --fail-on-blockers} says about the project. */
    @Test
    void aUsageErrorHasTheExitCodeTwo() {
        for (String[] args : new String[][] {
                {"migrate"},
                {"migrate", "sideways"},
                {"migrate", "analyze", "--sideways"},
                {"migrate", "analyze", "--from"},
                {"migrate", "analyze", "one", "two"}}) {
            CliException e = assertThrows(CliException.class, () -> CliParser.parse(args), String.join(" ", args));
            assertEquals(2, e.exitCode(), String.join(" ", args));
        }
    }

    @Test
    void theMessagesNameWhatToType() {
        CliException noSubCommand = assertThrows(CliException.class, () -> CliParser.parse(new String[]{"migrate"}));
        CliException unknownOption = assertThrows(CliException.class,
                () -> CliParser.parse(new String[]{"migrate", "analyze", "--sideways"}));
        CliException twoDirectories = assertThrows(CliException.class,
                () -> CliParser.parse(new String[]{"migrate", "analyze", "one", "two"}));

        assertTrue(noSubCommand.getMessage().contains("analyze"), noSubCommand.getMessage());
        assertTrue(unknownOption.getMessage().contains("--sideways"), unknownOption.getMessage());
        assertTrue(twoDirectories.getMessage().contains("one") && twoDirectories.getMessage().contains("two"),
                twoDirectories.getMessage());
    }

    @Test
    void otherUsageErrorsStillExitWithOne() {
        assertEquals(1, assertThrows(CliException.class, () -> CliParser.parse(new String[]{"pom"})).exitCode());
    }

    @Test
    void theHelpOptionShowsTheHelpOfTheGroup() {
        for (String[] args : new String[][] {{"migrate", "--help"}, {"migrate", "-h"}, {"migrate", "analyze", "--help"}}) {
            assertEquals("migrate", assertInstanceOf(Command.Help.class, CliParser.parse(args)).topic());
        }
    }

    @Test
    void theHelpDescribesTheCommandItsOptionsAndItsExitCodes() {
        String help = help("migrate");

        assertTrue(help.contains("vidocq migrate analyze"), help);
        assertTrue(help.contains("--from <source>"), help);
        assertTrue(help.contains("--fail-on-blockers"), help);
        assertTrue(help.contains("spring-boot") && help.contains("wildfly"), help);
        assertTrue(help.contains("Exit status") && help.contains("0") && help.contains("1") && help.contains("2"), help);
    }

    @Test
    void theGeneralHelpListsTheCommand() {
        assertTrue(help(null).contains("migrate analyze"), help(null));
    }

    private static String help(String topic) {
        PrintStream out = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            CliParser.printHelp(topic);
        } finally {
            System.setOut(out);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
