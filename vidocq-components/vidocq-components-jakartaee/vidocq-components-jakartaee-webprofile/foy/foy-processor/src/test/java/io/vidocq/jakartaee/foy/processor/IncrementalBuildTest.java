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
package io.vidocq.jakartaee.foy.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An IDE compiles the changed sources only, over the output of the previous build (Eclipse, VS Code): the services
 * file and the class index must still hold the classes it did not compile again (BUG-20261222-51).
 */
class IncrementalBuildTest {

    private static final String SERVICES = "META-INF/services/io.vidocq.jakartaee.foy.spi.gen.WebComponent";
    private static final String INDEX = "META-INF/foy/class-index.list";

    @TempDir Path out;

    @Test
    void aBuildOfOneClassKeepsTheOthers() throws Exception {
        assertTrue(CompileHarness.compile(out, sources()).success());

        var again = CompileHarness.compileAgain(out, Map.of("a.B", servlet("B", "/b") + " // edited"));

        assertTrue(again.success(), again.messages());
        assertEquals(List.of("a.A$$FoyComponent", "a.B$$FoyComponent"), sortedLines(again.resource(SERVICES)));
        assertEquals(List.of("a.A", "a.B", "a.Plain"), indexed(again.resource(INDEX)));
    }

    @Test
    void aRemovedClassLeavesBothFiles() throws Exception {
        assertTrue(CompileHarness.compile(out, sources()).success());
        // The IDE deletes a removed source's classes and the files a processor generated from it.
        try (Stream<Path> classes = Files.list(out.resolve("classes/a"))) {
            for (Path file : classes.filter(f -> f.getFileName().toString().startsWith("A")).toList()) {
                Files.delete(file);
            }
        }

        var again = CompileHarness.compileAgain(out, Map.of("a.B", servlet("B", "/b")));

        assertTrue(again.success(), again.messages());
        assertEquals(List.of("a.B$$FoyComponent"), sortedLines(again.resource(SERVICES)));
        assertEquals(List.of("a.B", "a.Plain"), indexed(again.resource(INDEX)));
    }

    private static Map<String, String> sources() {
        return Map.of("a.A", servlet("A", "/a"), "a.B", servlet("B", "/b"), "a.Plain", "package a; public class Plain {}");
    }

    private static String servlet(String name, String path) {
        return "package a; @jakarta.servlet.annotation.WebServlet(\"" + path + "\") public class " + name
                + " extends jakarta.servlet.http.HttpServlet {}";
    }

    private static List<String> sortedLines(String file) {
        return file.lines().filter(l -> !l.isBlank()).sorted().toList();
    }

    private static List<String> indexed(String index) {
        return index.lines().filter(l -> !l.startsWith("#")).map(l -> l.substring(0, l.indexOf('|'))).toList();
    }
}
