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
package io.vidocq.runtime.cli.build;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RunGoalsTest {

    @Test
    void devCompilesThenRunsTheDevGoalWithItsProfile() {
        assertEquals(List.of("process-classes", "vidocq:dev", "-Dmaven.compiler.failOnError=false",
                        "-Dvidocq.profile=dev"),
                RunGoals.dev("dev", false, 8080, false));
    }

    @Test
    void devPassesAnExplicitPortToTheApplicationAndTheDebugSwitch() {
        assertEquals(List.of("process-classes", "vidocq:dev", "-Dmaven.compiler.failOnError=false",
                        "-Dvidocq.profile=staging",
                        "-Dvidocq.dev.systemProperties=vidocq.chappe.listener.default.port=9090", "-Dvidocq.dev.debug=true"),
                RunGoals.dev("staging", true, 9090, true));
    }

    @Test
    void startRunsTheApplicationGoal() {
        assertEquals(List.of("vidocq:run"), RunGoals.run(false, 8080, null, false));
    }

    @Test
    void startPassesPortAndConfigFileTogetherAndTheDebugSwitch() {
        Path config = Path.of("/etc/app/vidocq.properties");

        assertEquals(List.of("vidocq:run",
                        "-Dvidocq.run.systemProperties=vidocq.chappe.listener.default.port=9090,vidocq.config.file=" + config,
                        "-Dvidocq.run.debug=true"),
                RunGoals.run(true, 9090, config, true));
    }

    /** Vidocq/vidocq#877: the HTTPS options are configuration keys of the application, the files absolute. */
    @Test
    void runPassesTheHttpsPortTheCertificateAndTheKeyAsSystemProperties() {
        Path cert = Path.of("certs", "server.crt");
        Path key = Path.of("/etc/app/server.key");

        assertEquals(List.of("vidocq:run", "-Dvidocq.run.systemProperties=vidocq.chappe.listener.default.port=9090,"
                        + "vidocq.https.port=0,vidocq.tls.cert=" + cert.toAbsolutePath() + ",vidocq.tls.key=" + key),
                RunGoals.run(true, 9090, null, false, new HttpsOptions(0, cert, key, false)));
        assertEquals(List.of("vidocq:run", "-Dvidocq.run.systemProperties=vidocq.https.port=9443"),
                RunGoals.run(false, 8080, null, false, new HttpsOptions(9443, null, null, false)));
    }

    /** {@code vidocq:run} generates no certificate: the switch of the dev mode never reaches it. */
    @Test
    void runIgnoresTheSelfSignedSwitch() {
        assertEquals(List.of("vidocq:run"),
                RunGoals.run(false, 8080, null, false, new HttpsOptions(null, null, null, true)));
    }

    @Test
    void devPassesTheHttpsOptionsNextToThePortAndAsksForTheSelfSignedCertificate() {
        assertEquals(List.of("process-classes", "vidocq:dev", "-Dmaven.compiler.failOnError=false",
                        "-Dvidocq.profile=dev",
                        "-Dvidocq.dev.systemProperties=vidocq.chappe.listener.default.port=9090,vidocq.https.port=9443",
                        "-Dvidocq.dev.httpsSelfSigned=true"),
                RunGoals.dev("dev", true, 9090, false, new HttpsOptions(9443, null, null, true)));
        Path cert = Path.of("/certs/dev.crt");
        Path key = Path.of("/certs/dev.key");
        assertEquals(List.of("process-classes", "vidocq:dev", "-Dmaven.compiler.failOnError=false",
                        "-Dvidocq.profile=dev",
                        "-Dvidocq.dev.systemProperties=vidocq.tls.cert=" + cert + ",vidocq.tls.key=" + key),
                RunGoals.dev("dev", false, 8080, false, new HttpsOptions(null, cert, key, false)));
    }

    /**
     * The goal opens the dev services from {@code target/classes/vidocq.properties} before its first run: without
     * {@code process-classes}, a clean project had none, and the Keycloak dev service fell back to realm
     * {@code master} (BUG-20261030-28).
     */
    @Test
    void testRunsTheContinuousTestingGoalAfterProcessClasses() {
        assertEquals(List.of("process-classes", "vidocq:test"), RunGoals.test(false));
    }

    @Test
    void testOnceRunsEveryTestOnceAndEnds() {
        assertEquals(List.of("process-classes", "vidocq:test", "-Dvidocq.test.once=true"), RunGoals.test(true));
    }

    /** Vidocq/vidocq#314: the commands of the goals the CLI had none for. */
    @Test
    void ideaWritesTheRunConfigurationsOrChecksThem() {
        assertEquals(List.of("vidocq:idea"), RunGoals.idea(null, null));
        assertEquals(List.of("vidocq:idea", "-Dvidocq.idea.check=true"), RunGoals.idea("true", null));
        assertEquals(List.of("vidocq:idea", "-Dvidocq.idea.check=strict", "-Dvidocq.idea.kind=application"),
                RunGoals.idea("strict", "application"));
    }

    /** {@code start}, the name of 0.4.0, gives the goals of {@code run} (Vidocq/vidocq#779). */
    @Test
    @SuppressWarnings("removal")
    void theDeprecatedStartIsRun() {
        Path config = Path.of("/etc/app/vidocq.properties");

        assertEquals(RunGoals.run(true, 9090, config, true), RunGoals.start(true, 9090, config, true));
    }
}
