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
package io.vidocq.runtime.it.applayer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scope a client interface is given at start, on a {@code vidocq:package} distribution. Cyrano's build
 * compatible extension reads {@code <interface>/mp-rest/scope} at each start (MicroProfile Rest Client 4.0, "Support
 * for MicroProfile Config"), so it is the one extension that runs at start of the packaged application, and the
 * client proxy of an {@code @ApplicationScoped} client is still a class the build wrote: no {@code
 * java.lang.reflect.Proxy} built at start, no {@code RUNTIME CODE GENERATION FALLBACK}. The in-process tests built
 * the application from its classes; only a packaged one starts from the record the build froze (BUG-20261205-60).
 */
class AppLayerCyranoScopeIT {

    private static final String STARTED = "Vidocq - Started in";
    private static final String APPLICATION_SCOPED = "jakarta.enterprise.context.ApplicationScoped";
    private static final String DEPENDENT = "jakarta.enterprise.context.Dependent";
    private static final String SCOPE_KEY = "acme.cyrano.ScopedClient/mp-rest/scope";
    /** The MicroProfile Config mapping of the key: every character that is not a letter or a digit becomes {@code _}. */
    private static final String SCOPE_VARIABLE = "ACME_CYRANO_SCOPEDCLIENT_MP_REST_SCOPE";
    /** The cdi extensions row of the detailed report: Cyrano's extension alone runs at start, the others are frozen. */
    private static final Pattern ONE_RUNS_AT_START = Pattern.compile(
            "cdi extensions\\s+\\d+ extensions? frozen at build, 1 run at start: CyranoRestClientCdiExtension\\s*$",
            Pattern.MULTILINE);

    @Test
    void aPackagedClientTakesItsScopeFromTheKeyGivenAtStart(@TempDir Path dir) throws Exception {
        Path project = Fixture.copy(dir).resolve("cyrano");
        Path build = Fixture.logs().resolve("cyrano-build.log");
        Fixture.awaitSuccess(Fixture.start(project, build, "package", "vidocq:package", "-DskipTests"), build,
                "vidocq:package");
        List<String> distribution = List.of("sh", distributionScript(project.resolve("target")).toString());

        assertScope(distribution, "cyrano-system-property", APPLICATION_SCOPED,
                Map.of("JAVA_OPTS", "-D" + SCOPE_KEY + "=" + APPLICATION_SCOPED));
        assertScope(distribution, "cyrano-environment", APPLICATION_SCOPED,
                Map.of(SCOPE_VARIABLE, APPLICATION_SCOPED));
        assertScope(distribution, "cyrano-no-key", DEPENDENT, Map.of());
    }

    /** Starts the distribution with {@code settings}, and checks what the bean of the client and the log say. */
    private static void assertScope(List<String> command, String name, String scope, Map<String, String> settings)
            throws Exception {
        Path log = Fixture.logs().resolve(name + "-run.log");
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("JAVA_OPTS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().putAll(settings);
        Process run = builder.start();
        try {
            Fixture.awaitLog(run, log, STARTED);
            String probe;
            try (HttpClient client = HttpClient.newHttpClient()) {
                probe = Fixture.get(client, Fixture.served(log) + "/api/probe").body();
            }
            assertEquals("scope=" + scope + " jdkProxy=false", probe, name);

            String out = Fixture.read(log);
            assertFalse(out.contains("RUNTIME CODE GENERATION FALLBACK"), name + ": no fallback:\n" + out);
            assertTrue(ONE_RUNS_AT_START.matcher(out).find(), name + ": one extension runs at start:\n" + out);
        } finally {
            Fixture.stop(run);
        }
    }

    /** The launch script of the distribution, the one {@code .sh} under a {@code bin}. */
    private static Path distributionScript(Path target) throws Exception {
        try (Stream<Path> files = Files.walk(target, 3)) {
            List<Path> scripts = files.filter(file -> file.getFileName().toString().endsWith(".sh")
                    && file.getParent().getFileName().toString().equals("bin")).toList();
            assertEquals(1, scripts.size(), () -> "one launch script expected under " + target + ": " + scripts);
            return scripts.getFirst();
        }
    }
}
