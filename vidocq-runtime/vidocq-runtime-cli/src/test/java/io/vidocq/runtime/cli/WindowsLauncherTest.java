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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * cmd.exe looks in the current directory before the {@code PATH} for a command given by its bare name: a launcher
 * that calls {@code java} runs the {@code java.bat} of the project it is started in.
 */
class WindowsLauncherTest {

    private static final Path LAUNCHER = Path.of("src", "assembly", "bin", "vidocq.cmd");

    @Test
    void theLauncherNeverCallsJavaByItsBareName() throws IOException {
        List<String> bare = Files.readAllLines(LAUNCHER).stream()
                .map(String::strip)
                .filter(line -> !line.startsWith("rem ") && !line.startsWith("@REM"))
                .filter(line -> line.matches("(?i)^(call\\s+)?\"?java(\\.exe)?\"?(\\s.*)?$"))
                .toList();
        assertEquals(List.of(), bare);
    }

    @Test
    void theLauncherResolvesJavaFromJavaHomeOrFromThePathAlone() throws IOException {
        String script = Files.readString(LAUNCHER);
        assertTrue(script.contains("%JAVA_HOME%\\bin\\java.exe"), "JAVA_HOME");
        assertTrue(script.contains("%%~$PATH:i"), "the PATH alone, never the current directory");
        assertTrue(script.contains("\"%JAVACMD%\" --module-path"), "the resolved path runs the CLI");
    }
}
