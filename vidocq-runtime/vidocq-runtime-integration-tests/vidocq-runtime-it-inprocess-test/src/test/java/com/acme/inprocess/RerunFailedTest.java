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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A runner that resolves the test classes before any launcher session opens, as IntelliJ IDEA's <em>Rerun Failed
 * Tests</em> does on JUnit 6 (BUG-20261223-50): with the early hook of the IDE's test agent, the {@code @VidocqTest}
 * methods run from the application layer; without it, they fail with a message that names the runner and the hook.
 * The runner gets a JVM of its own, where no launcher session is open yet.
 */
class RerunFailedTest {

    private static final List<String> METHODS = List.of(
            HttpTest.class.getName() + "#theApplicationAnswersOverHttp(io.vidocq.runtime.junit.VidocqApplication)",
            SessionPerRequestFixture.class.getName() + "#theTestClassComesFromTheApplicationLayer()");

    @Test
    void withTheEarlyHookTheMethodsRunFromTheApplicationLayer() throws IOException, InterruptedException {
        OwnJvm.Run run = rerun("early");

        assertTrue(run.output().contains("found=2 succeeded=2 failed=0"), run.output());
        assertEquals(0, run.exitValue(), run.output());
    }

    @Test
    void withoutItTheFailureNamesTheRunnerAndTheHook() throws IOException, InterruptedException {
        OwnJvm.Run run = rerun("late");

        assertTrue(run.output().contains("Rerun Failed Tests"), run.output());
        assertTrue(run.output().contains("io.vidocq.runtime.junit.EarlyTestLayer"), run.output());
        assertEquals(1, run.exitValue(), run.output());
    }

    private static OwnJvm.Run rerun(String mode) throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>();
        arguments.add(mode);
        arguments.addAll(METHODS);
        return OwnJvm.run(RerunFailedRunner.class, arguments);
    }
}
