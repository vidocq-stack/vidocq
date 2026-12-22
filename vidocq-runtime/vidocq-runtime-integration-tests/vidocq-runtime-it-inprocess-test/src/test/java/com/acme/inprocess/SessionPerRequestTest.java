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
package com.acme.inprocess;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A runner that discovers the test classes in one launcher session and executes them in another, as Eclipse's does
 * (BUG-20261222-22): the @VidocqTest classes run, from the application layer their discovery loaded them in.
 *
 * <p>The runner gets a JVM of its own: in this one, Surefire's launcher session stays open around every test, and
 * the sessions of a nested launcher never close the outer one.
 */
class SessionPerRequestTest {

    @Test
    void classesDiscoveredInOneSessionRunInTheNext() throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        // The options of this JVM: the module path of the runtime libraries that vidocq:test-path gives Surefire, and
        // the agents; a debugger's would bind its port a second time.
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(argument -> !argument.startsWith("-agentlib:jdwp"))
                .forEach(command::add);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        String runtimePath = System.getProperty("vidocq.test.runtimePath");
        if (runtimePath != null) {
            command.add("-Dvidocq.test.runtimePath=" + runtimePath);
        }
        command.add(SessionPerRequestRunner.class.getName());
        command.add(SessionPerRequestFixture.class.getName());
        command.add(InjectionTest.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(2, TimeUnit.MINUTES), output);

        assertTrue(output.contains(SessionPerRequestFixture.class.getName() + " found=2 succeeded=2 failed=0"), output);
        assertTrue(output.contains(InjectionTest.class.getName() + " found=3 succeeded=3 failed=0"), output);
        assertEquals(0, process.exitValue(), output);
    }
}
