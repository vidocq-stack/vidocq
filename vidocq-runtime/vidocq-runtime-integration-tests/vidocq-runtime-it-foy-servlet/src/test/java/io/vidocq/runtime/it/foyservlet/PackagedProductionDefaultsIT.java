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
package io.vidocq.runtime.it.foyservlet;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.spi.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The distribution a user unpacks, not the application classes on the test JVM's module path (#1539). */
class PackagedProductionDefaultsIT {

    private static final Pattern HTTPS = Pattern.compile(
            "Chappe listener 'https' started on https://127\\.0\\.0\\.1:(\\d+)/");
    private static final Pattern PROD = Pattern.compile("\\blaunch\\s+prod \\((?:auto: )?no dev or test signal\\)");
    private static final Pattern TIMEOUT = Pattern.compile("\\bSession timeout\\s+30 min\\b");
    private static final String AUDIT = "io.vidocq.security.audit|";
    private static final String EVENT = AUDIT + "event=access outcome=denied mechanism=- user=- "
            + "remote=127.0.0.1 uri=/audit-event reason=excluded";

    @TempDir
    static Path work;
    private static Path distribution;
    private static List<Path> libraries;
    private static LoopbackTls tls;

    @BeforeAll
    static void unpack() throws Exception {
        Path built = Path.of(System.getProperty("it.distribution"));
        Path zip = built.resolveSibling(built.getFileName() + "-dist.zip");
        assertTrue(Files.isRegularFile(zip), "vidocq:package did not produce the distribution ZIP");
        try (var discard = new PrintWriter(Writer.nullWriter())) {
            assertEquals(0, ToolProvider.findFirst("jar").orElseThrow().run(discard, discard,
                    "--extract", "--file", zip.toString(), "--dir", work.toString()), "extract distribution");
        }
        distribution = work.resolve(built.getFileName());
        try (var files = Files.walk(distribution)) {
            libraries = files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jar")).sorted().toList();
        }
        recordBuild(built.getParent());
        tls = LoopbackTls.create(work);
        // JUL localizes the level name. Test the logger and its payload, not the operator's display format.
        Files.writeString(work.resolve("logging.properties"), """
                handlers=java.util.logging.ConsoleHandler
                .level=INFO
                io.vidocq.security.audit.level=WARNING
                java.util.logging.ConsoleHandler.formatter=java.util.logging.SimpleFormatter
                java.util.logging.SimpleFormatter.format=%3$s|%5$s%n
                """);
    }

    private static void recordBuild(Path target) throws IOException {
        String revision = System.getProperty("it.revision", "");
        String source = revision.matches("[0-9a-f]+") ? revision : "unavailable";
        if (Boolean.getBoolean("it.dirty")) source += " (dirty)";
        var extensions = libraries.stream().map(path -> path.getFileName().toString())
                .filter(name -> name.contains("-extension-")).toList();
        Files.write(target.resolve("packaged-defaults.txt"), List.of(
                "revision: " + source, "JDK: " + Runtime.version(), "format: ZIP (app/lib/bin)",
                "extensions: " + String.join(", ", extensions)));
    }

    @Test
    void developmentToolsAreAbsentFromTheDistribution() throws IOException {
        assertFalse(libraries.isEmpty(), "expected the packaged application and its libraries");
        for (Path path : libraries) {
            String name = path.getFileName().toString();
            assertFalse(name.startsWith("vidocq-runtime-devconsole-extension-")
                    || name.startsWith("vidocq-runtime-devservices-") || name.startsWith("vidocq-runtime-devservice-"),
                    () -> "unexpected development tool: " + name);
            try (var jar = new JarFile(path.toFile())) {
                var manifest = jar.getManifest();
                assertFalse(manifest != null && "true".equalsIgnoreCase(
                        manifest.getMainAttributes().getValue("Vidocq-Dev-Only")), () -> "dev-only JAR: " + name);
            }
        }
    }

    @Test
    void productionUsesSessionDefaultsAndLogsTheAuditEventWithoutHsts() throws Exception {
        verifyLaunch(false);
    }

    @Test
    void productionSendsHstsWhenConfigured() throws Exception {
        verifyLaunch(true);
    }

    private static void verifyLaunch(boolean hsts) throws Exception {
        try (var reader = Executors.newVirtualThreadPerTaskExecutor();
             var client = HttpClient.newBuilder().sslContext(tls.clientContext()).proxy(HttpClient.Builder.NO_PROXY)
                     .connectTimeout(Duration.ofSeconds(15)).build()) {
            Process application = launch(hsts);
            try (var output = application.inputReader(StandardCharsets.UTF_8)) {
                try {
                    int port = reader.submit(() -> startup(output)).get(1, TimeUnit.MINUTES);
                    URI base = URI.create("https://127.0.0.1:" + port);
                    checkSession(get(client, base.resolve("/cart?add=apple")), hsts);
                    assertEquals(403, get(client, base.resolve("/audit-event")).statusCode());
                    var event = reader.submit(() -> output.lines().filter(line -> line.startsWith(AUDIT))
                            .findFirst().filter(EVENT::equals).isPresent());
                    assertTrue(event.get(15, TimeUnit.SECONDS),
                            "expected the seven ordered fields on the audit logger");
                } finally {
                    // Terminate before closing the reader: it may still be blocked on a timed-out boot.
                    stop(application);
                }
            }
            assertFalse(Files.exists(work.resolve("target/vidocq-dev-services.json")), "development service state");
        }
    }

    private static Process launch(boolean hsts) throws IOException {
        Path bin = distribution.resolve("bin");
        String name = System.getProperty("it.application");
        ProcessBuilder launcher = File.separatorChar == '\\'
                ? new ProcessBuilder("cmd.exe", "/d", "/c", bin.resolve(name + ".cmd").toString())
                : new ProcessBuilder("/bin/sh", bin.resolve(name + ".sh").toString());
        var env = launcher.environment();
        env.keySet().retainAll(Set.of("PATH", "Path", "SystemRoot", "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL"));
        env.put("JAVA_HOME", System.getProperty("java.home"));
        env.put("VIDOCQ_TLS_KEY_STORE", tls.store().toString());
        env.put(LoopbackTls.PASSWORD_ENV, tls.password());
        env.put("JAVA_OPTS", "-Djava.util.logging.config.file=logging.properties -Dvidocq.startup.report=detailed"
                + " -Dvidocq.http.host=127.0.0.1 -Dvidocq.http.port=0 -Dvidocq.http.insecure-requests=disabled"
                + " -Dvidocq.https.host=127.0.0.1 -Dvidocq.https.port=0"
                + (hsts ? " -Dvidocq.https.hsts.max-age=PT5M" : ""));
        return launcher.directory(work.toFile()).redirectErrorStream(true).start();
    }

    private static int startup(BufferedReader output) throws IOException {
        int port = 0;
        boolean production = false;
        boolean defaultTimeout = false;
        for (String line; (line = output.readLine()) != null; ) {
            var listener = HTTPS.matcher(line);
            if (listener.find()) port = Integer.parseInt(listener.group(1));
            production |= PROD.matcher(line).find();
            defaultTimeout |= TIMEOUT.matcher(line).find();
            assertFalse(line.contains("Vidocq dev console:"), "development console started");
            if (line.contains("Vidocq - Started in ")) {
                assertTrue(production, "the launcher must detect prod without a mode override");
                assertTrue(defaultTimeout, "the live ServletContext must report a 30-minute session timeout");
                assertTrue(port > 0, "expected the bound HTTPS loopback port");
                return port;
            }
        }
        throw new AssertionError("the packaged application exited before startup completed");
    }

    private static HttpResponse<String> get(HttpClient client, URI uri)
            throws InterruptedException, ExecutionException, TimeoutException {
        // Bound the whole exchange, including delivery of the response body after the headers.
        var response = client.sendAsync(HttpRequest.newBuilder(uri).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            return response.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException | TimeoutException e) {
            response.cancel(true);
            throw e;
        }
    }

    private static void checkSession(HttpResponse<String> response, boolean hsts) {
        assertEquals(200, response.statusCode());
        assertTrue("apple".equals(response.body()), "the servlet returned the requested cart item");
        var headers = response.headers();
        assertTrue(headers.firstValue("X-Powered-By").filter("foy"::equals).isPresent(), "Foy served the request");
        var cookies = headers.allValues("Set-Cookie").stream().filter(c -> c.startsWith("JSESSIONID=")).toList();
        assertEquals(1, cookies.size(), "one session cookie");
        var attributes = Arrays.asList(cookies.getFirst().split(";\\s*"));
        assertTrue(attributes.containsAll(List.of("HttpOnly", "Secure", "SameSite=Lax")), "session cookie flags");
        var policy = headers.allValues("Strict-Transport-Security");
        assertTrue(hsts ? policy.equals(List.of("max-age=300")) : policy.isEmpty(), "HSTS opt-in");
    }

    private static void stop(Process application) throws InterruptedException, ExecutionException, TimeoutException {
        // The POSIX launcher execs Java; the Windows launcher starts a child JVM.
        var children = application.descendants().toList();
        try {
            children.forEach(ProcessHandle::destroy);
            for (var child : children) child.onExit().get(15, TimeUnit.SECONDS);
            application.destroy();
            assertTrue(application.waitFor(Duration.ofSeconds(15)), "launcher did not stop gracefully");
        } finally {
            children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            if (application.isAlive()) application.destroyForcibly().waitFor(Duration.ofSeconds(15));
        }
    }
}
