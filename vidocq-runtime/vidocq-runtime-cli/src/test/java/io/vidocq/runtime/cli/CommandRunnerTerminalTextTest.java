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
 */
package io.vidocq.runtime.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the project holds reaches the terminal as text, never as control sequences. */
class CommandRunnerTerminalTextTest {

    private static final String ESC = "\u001B";

    @Test
    void configListEscapesTheControlCharactersOfKeysAndValues(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        Files.writeString(dir.resolve("src/main/resources/vidocq.properties"),
                "a.b=x" + ESC + "]52;c;Zm9v\u0007" + ESC + "[2K\nk" + ESC + "[31m.y=\u009B1;2m\n");

        String out = captured(() -> assertEquals(0, CommandRunner.runConfigList(dir)));

        assertNoControl(out);
        assertTrue(out.contains("a.b=x\\u001B]52;c;Zm9v\\u0007\\u001B[2K"), out);
        assertTrue(out.contains("k\\u001B[31m.y=\\u009B1;2m"), out);
    }

    @Test
    void configGetEscapesTheValue(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        Files.writeString(dir.resolve("src/main/resources/vidocq.properties"), "k=v" + ESC + "[2Kw\n");

        String out = captured(() -> assertEquals(0, CommandRunner.runConfigGet(
                new Command.Config.Get("k"), dir)));

        assertNoControl(out);
        assertTrue(out.contains("v\\u001B[2Kw"), out);
    }

    @Test
    void infoEscapesTheProfileAndThePomRuntimeVersion(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(dir.resolve("pom.xml"), "<project><parent><groupId>io.vidocq.runtime</groupId>"
                + "<artifactId>vidocq-runtime-parent</artifactId><version>1.0&#x9B;2K</version></parent></project>");
        Files.writeString(dir.resolve("src/main/resources/vidocq.properties"),
                "vidocq.profile=dev" + ESC + "]52;c;Zm9v\u0007\n");

        String out = captured(() -> assertEquals(0, CommandRunner.runInfo(dir)));

        assertNoControl(out);
        assertTrue(out.contains("dev\\u001B]52;c;Zm9v\\u0007"), out);
        assertTrue(out.contains("1.0\\u009B2K"), out);
    }

    /** Only the colours the CLI itself chooses stay; the project's text has none. */
    private static void assertNoControl(String out) {
        String withoutOwnColours = out.replaceAll(ESC + "\\[[0-9;]*m", "");
        assertFalse(withoutOwnColours.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r'
                && c != '\t'), withoutOwnColours);
    }

    private static String captured(Runnable action) {
        PrintStream originalOut = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setOut(originalOut);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
