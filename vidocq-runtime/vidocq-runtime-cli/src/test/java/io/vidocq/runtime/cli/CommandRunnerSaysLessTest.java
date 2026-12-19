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

import io.vidocq.runtime.cli.update.UpdateNotice;
import io.vidocq.runtime.tooling.ProjectSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Vidocq/vidocq#353: a CLI that says less and helps more. */
class CommandRunnerSaysLessTest {

    private String err = "";

    @Test
    void infoSummarisesTheProjectWithoutRunningMaven(@TempDir Path dir) throws IOException {
        CommandRunner.runCreate(new Command.Create(new ProjectSpec("demo", "com.acme", "com.acme.demo",
                Set.of("rest-cassini"), "0.4.0", false)), dir);
        Path project = dir.resolve("demo");
        Files.writeString(project.resolve("src/main/resources/vidocq.properties"), "vidocq.profile = staging\n");

        String out = captured(() -> assertEquals(0, CommandRunner.runInfo(project)));

        assertTrue(out.contains("Java version:"), out);
        assertTrue(out.lines().anyMatch(l -> l.matches("\\s+Main module:\\s+com\\.acme\\.demo")), out);
        assertTrue(out.lines().anyMatch(l -> l.matches("\\s+Runtime version:\\s+0\\.4\\.0")), out);
        assertTrue(out.lines().anyMatch(l -> l.matches("\\s+Extensions:\\s+1 declared.*vidocq extension list.*")),
                out);
        assertTrue(out.lines().anyMatch(l -> l.matches("\\s+Profile:\\s+staging.*vidocq\\.properties.*")), out);
        assertFalse(out.contains("resolving the project's runtime dependencies"), out);
    }

    @Test
    void infoOutsideAProjectSaysSo(@TempDir Path dir) {
        String out = captured(() -> assertEquals(0, CommandRunner.runInfo(dir)));

        assertTrue(out.contains("Java version:"), out);
        assertTrue(out.contains("(no pom.xml in this directory)"), out);
    }

    @Test
    void anUnknownKeyIsSetWithAWarningAndTheKeyMeant(@TempDir Path dir) throws IOException {
        pom(dir);
        String out = captured(() -> assertEquals(0,
                CommandRunner.runConfigSet(new Command.Config.Set("vidocq.htpp.port", "8081"), dir)));

        assertTrue(out.contains("No Vidocq module reads 'vidocq.htpp.port'. Did you mean 'vidocq.http.port'?"), out);
        assertEquals("vidocq.htpp.port=8081", Files.readString(config(dir)).strip());
    }

    /**
     * The application reads {@code src/main/resources} only: a project without that folder gets it, and a file an
     * earlier {@code config set} wrote at the root is named and left alone (BUG-20261205-21).
     */
    @Test
    void configSetDoesNotWriteThroughALink(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        pom(project);
        Path outside = Files.writeString(dir.resolve("outside.txt"), "keep\n");
        Files.createDirectories(config(project).getParent());
        Files.createSymbolicLink(config(project), outside);

        captured(() -> assertEquals(1,
                CommandRunner.runConfigSet(new Command.Config.Set("vidocq.http.port", "8081"), project)));

        assertEquals("keep\n", Files.readString(outside));
        assertTrue(err.contains("symbolic link"), err);
    }

    @Test
    void configSetWritesTheFileTheApplicationReads(@TempDir Path dir) throws IOException {
        pom(dir);
        Files.writeString(dir.resolve("vidocq.properties"), "vidocq.http.port=8081\n");

        String out = captured(() -> assertEquals(0,
                CommandRunner.runConfigSet(new Command.Config.Set("vidocq.http.port", "8082"), dir)));

        assertEquals("vidocq.http.port=8082", Files.readString(config(dir)).strip());
        assertEquals("vidocq.http.port=8081\n", Files.readString(dir.resolve("vidocq.properties")));
        assertTrue(out.contains("src/main/resources/vidocq.properties"), out);
        assertTrue(err.contains("the application does not read"), err);
    }

    /**
     * BUG-20261209-140 (Vidocq/vidocq#1005): a file written for the old rule, in ISO-8859-1, is read as the runtime
     * reads it, and written back in UTF-8, which the runtime reads as written.
     */
    @Test
    void configSetRewritesAnIso88591FileInUtf8(@TempDir Path dir) throws IOException {
        pom(dir);
        Files.createDirectories(config(dir).getParent());
        Files.writeString(config(dir), "shop.chef=Sébastien\n", StandardCharsets.ISO_8859_1);

        captured(() -> assertEquals(0,
                CommandRunner.runConfigSet(new Command.Config.Set("shop.city", "Besançon"), dir)));

        assertEquals("shop.chef=Sébastien\nshop.city=Besançon",
                Files.readString(config(dir), StandardCharsets.UTF_8).strip());
    }

    /** {@code config get} and {@code list} answer what the application reads, the rest on the error output. */
    @Test
    void configGetAndListReadTheFileTheApplicationReads(@TempDir Path dir) throws IOException {
        pom(dir);
        Files.writeString(dir.resolve("vidocq.properties"), "vidocq.http.port=8081\n");

        assertEquals("", captured(() -> assertEquals(1, CommandRunner.runConfigList(dir))));
        assertTrue(err.contains("No src/main/resources/vidocq.properties"), err);

        Files.createDirectories(config(dir).getParent());
        Files.writeString(config(dir), "vidocq.http.port=8082\n");
        assertEquals("8082", captured(() -> assertEquals(0,
                CommandRunner.runConfigGet(new Command.Config.Get("vidocq.http.port"), dir))).strip());
        assertTrue(err.contains("the application does not read"), err);
        assertEquals("vidocq.http.port=8082",
                captured(() -> assertEquals(0, CommandRunner.runConfigList(dir))).strip());
    }

    @Test
    void configSetOutsideAProjectWritesNothing(@TempDir Path dir) throws IOException {
        captured(() -> assertEquals(1,
                CommandRunner.runConfigSet(new Command.Config.Set("vidocq.http.port", "8082"), dir)));

        assertTrue(err.contains("No pom.xml"), err);
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void aKnownOrAnApplicationKeyIsSetSilently(@TempDir Path dir) throws IOException {
        pom(dir);
        String out = captured(() -> {
            CommandRunner.runConfigSet(new Command.Config.Set("vidocq.http.port", "8081"), dir);
            CommandRunner.runConfigSet(new Command.Config.Set("greeting", "hi"), dir);
        });

        assertFalse(out.contains("No Vidocq module reads"), out);
    }

    /** The file is the person's: a typing error is said at once, not after a build (BUG-20261205-20). */
    @Test
    void runRefusesAConfigFileThatDoesNotExist(@TempDir Path dir) {
        Path missing = dir.resolve("staging.properties");

        captured(() -> assertEquals(1, CommandRunner.run(
                CliParser.parse(new String[] {"run", "--config", missing.toString()}))));

        assertTrue(err.contains("--config: no such file: " + missing), err);
    }

    @Test
    void theCatalogIsListedByFamilyWithoutTheWordOffline() {
        String out = captured(() -> assertEquals(0,
                CommandRunner.run(CliParser.parse(new String[] {"extension", "list", "--available"}))));

        List<String> headings = out.lines().filter(l -> l.matches("  [A-Z][\\w ]+")).map(String::strip).toList();
        assertEquals(List.of("Jakarta EE", "MicroProfile", "Data", "Web"), headings, out);
        assertTrue(out.indexOf("rest-cassini") > out.indexOf("Jakarta EE")
                && out.indexOf("rest-cassini") < out.indexOf("MicroProfile"), out);
        assertTrue(out.contains("health-knock"), out);
        assertFalse(out.toLowerCase(Locale.ROOT).contains("offline"), out);
        assertFalse(out.contains("registry"), out);
    }

    /** Commands whose output a script reads, and the update itself, never carry the notice. */
    @Test
    void noUpdateNoticeForMachineReadOutputOrTheUpdateItself() {
        for (String[] args : new String[][] {{"version"}, {"completion", "bash"}, {"config", "get", "a"},
                {"update"}, {"update", "--check"}}) {
            assertSame(UpdateNotice.NONE, CommandRunner.updateNotice(CliParser.parse(args)), String.join(" ", args));
        }
    }

    /** Surefire runs the CLI from its classes, not from an installation: there is nothing to update. */
    @Test
    void noUpdateNoticeForACliThatWasNotInstalled() {
        assertSame(UpdateNotice.NONE, CommandRunner.updateNotice(CliParser.parse(new String[] {"info"})));
    }

    private static void pom(Path dir) throws IOException {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
    }

    private static Path config(Path dir) {
        return dir.resolve("src/main/resources/vidocq.properties");
    }

    /** What {@code action} writes to the standard output; {@link #err} has what it writes to the other one. */
    private String captured(Runnable action) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        err = errors.toString(StandardCharsets.UTF_8);
        return out.toString(StandardCharsets.UTF_8);
    }
}
