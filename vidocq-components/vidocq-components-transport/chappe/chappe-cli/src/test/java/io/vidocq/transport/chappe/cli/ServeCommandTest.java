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
package io.vidocq.transport.chappe.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.cli.yaml.YamlReader;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end integration tests for the {@code chappe serve} subcommand. */
class ServeCommandTest {

    private Server server;
    private final HttpClient client =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void servesIndexFromYamlConfig(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "<h1>chappe</h1>");
        Files.writeString(docroot.resolve("style.css"), "body{margin:0}");

        Path yml = tmp.resolve("config.yml");
        Files.writeString(yml, """
                server:
                  port: 0
                static:
                  root: %s
                  cache-control: "max-age=60"
                headers:
                  always:
                    X-Content-Type-Options: nosniff
                """.formatted(docroot));

        CliArgs args = CliArgs.parse(new String[] {"serve", "--config", yml.toString()});
        ChappeConfig yaml = ConfigLoader.load(yml);
        ServeCommand.Effective eff = ServeCommand.Effective.resolve(args, yaml);
        server = ServeCommand.start(eff);

        HttpResponse<String> r = get("/");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("chappe"));
        assertEquals("nosniff", r.headers().firstValue("X-Content-Type-Options").orElse(null));
        assertEquals("max-age=60", r.headers().firstValue("Cache-Control").orElse(null));

        HttpResponse<String> css = get("/style.css");
        assertEquals(200, css.statusCode());
        assertTrue(css.body().contains("margin:0"));
    }

    @Test
    void cliFlagsOverrideYaml(@TempDir Path tmp) throws Exception {
        Path doc1 = Files.createDirectory(tmp.resolve("a"));
        Files.writeString(doc1.resolve("index.html"), "from-a");
        Path doc2 = Files.createDirectory(tmp.resolve("b"));
        Files.writeString(doc2.resolve("index.html"), "from-b");

        Path yml = tmp.resolve("c.yml");
        Files.writeString(yml, "static:\n  root: " + doc1 + "\n");

        CliArgs args = CliArgs.parse(
                new String[] {"serve", "--config", yml.toString(), "--root", doc2.toString(), "--port", "0"});
        ChappeConfig yaml = ConfigLoader.load(yml);
        ServeCommand.Effective eff = ServeCommand.Effective.resolve(args, yaml);
        server = ServeCommand.start(eff);

        assertEquals("from-b", get("/").body());
    }

    @Test
    void notFoundFileFromConfig(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "home");
        Files.writeString(docroot.resolve("404.html"), "<h1>oops</h1>");

        Path yml = tmp.resolve("config.yml");
        Files.writeString(yml, """
                server:
                  port: 0
                static:
                  root: %s
                  fallback: /404.html
                """.formatted(docroot));

        CliArgs args = CliArgs.parse(new String[] {"serve", "--config", yml.toString()});
        ChappeConfig yaml = ConfigLoader.load(yml);
        ServeCommand.Effective eff = ServeCommand.Effective.resolve(args, yaml);
        server = ServeCommand.start(eff);

        HttpResponse<String> r = get("/no-such-thing");
        assertEquals(404, r.statusCode());
        assertTrue(r.body().contains("oops"));
    }

    @Test
    void stagingHeaderAbsentWhenEnvNotSet(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "home");

        ChappeConfig yaml =
                ChappeConfig.from(io.vidocq.transport.chappe.cli.yaml.YamlReader.parse("""
                static:
                  root: %s
                headers:
                  staging:
                    X-Robots-Tag: "noindex, nofollow"
                """.formatted(docroot)));
        CliArgs args = CliArgs.parse(new String[] {"serve", "--port", "0"});
        ServeCommand.Effective eff = ServeCommand.Effective.resolve(args, yaml);
        server = ServeCommand.start(eff);

        HttpResponse<String> r = get("/");
        // STAGING env var is not set in the test JVM
        assertNull(r.headers().firstValue("X-Robots-Tag").orElse(null));
    }

    @Test
    void cliHeaderFlagInjectsHeader(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "home");

        CliArgs args = CliArgs.parse(
                new String[] {"serve", "--root", docroot.toString(), "--port", "0", "--header", "X-Foo=bar"});
        ServeCommand.Effective eff = ServeCommand.Effective.resolve(args, ChappeConfig.EMPTY);
        server = ServeCommand.start(eff);

        HttpResponse<String> r = get("/");
        assertEquals("bar", r.headers().firstValue("X-Foo").orElse(null));
    }

    /**
     * {@code --access-log} writes one Apache CLF line per request on standard output, as the CLI documents for a
     * container runtime to collect (BUG-20261123-53): it went to the {@code io.vidocq.transport.chappe.access} system logger,
     * which the JDK prints on standard error, with a header line, when it prints it at all.
     */
    @Test
    void accessLogLinesGoToStandardOutput(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "home");
        CliArgs args =
                CliArgs.parse(new String[] {"serve", "--root", docroot.toString(), "--port", "0", "--access-log"});
        ServeCommand.Effective eff = ServeCommand.Effective.resolve(args, ChappeConfig.EMPTY);

        PrintStream stdout = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            server = ServeCommand.start(eff);
            assertEquals(200, get("/index.html").statusCode());
        } finally {
            System.setOut(stdout);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("\"GET /index.html HTTP/1.1\" 200 "), "standard output: " + out);
    }

    @Test
    void rootMissingRaisesAtStart() {
        CliArgs args = CliArgs.parse(new String[] {"serve", "--port", "0"});
        ServeCommand.Effective eff = ServeCommand.Effective.resolve(args, ChappeConfig.EMPTY);
        try {
            server = ServeCommand.start(eff);
            throw new AssertionError("expected start() to fail without root");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("root"));
        }
    }

    /** A fallback flag replaces the fallback of the YAML, whichever of the two keys it sets (BUG-20261205-17). */
    @Test
    void theFallbackFlagWinsOverTheSpaFallbackOfTheYaml(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "app");
        Files.writeString(docroot.resolve("404.html"), "oops");
        ChappeConfig yaml = staticConfig(docroot, "spa-fallback: /index.html");

        serve(yaml, "--fallback", "/404.html");

        HttpResponse<String> r = get("/no-such-thing");
        assertEquals(404, r.statusCode());
        assertEquals("oops", r.body());
    }

    @Test
    void theSpaFallbackFlagWinsOverTheFallbackOfTheYaml(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "app");
        Files.writeString(docroot.resolve("404.html"), "oops");
        ChappeConfig yaml = staticConfig(docroot, "fallback: /404.html");

        serve(yaml, "--spa-fallback", "/index.html");

        HttpResponse<String> r = get("/no-such-thing");
        assertEquals(200, r.statusCode());
        assertEquals("app", r.body());
    }

    /** Each folder serves the first of {@code index-files} it holds; only the first entry was read. */
    @Test
    void everyIndexFileIsTriedInOrder(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("home.html"), "home");
        Files.writeString(docroot.resolve("index.html"), "index");
        Files.writeString(Files.createDirectory(docroot.resolve("docs")).resolve("index.html"), "docs index");
        Files.createDirectory(docroot.resolve("empty"));
        ChappeConfig yaml = staticConfig(docroot, "index-files: [home.html, index.html]");

        serve(yaml);

        assertEquals("home", get("/").body());
        assertEquals("docs index", get("/docs/").body());
        assertEquals(404, get("/empty/").statusCode());
    }

    @Test
    void aRootThatIsNotADirectoryFailsTheStart(@TempDir Path tmp) throws Exception {
        Path missing = tmp.resolve("no-such");
        Path file = Files.writeString(tmp.resolve("file.txt"), "");

        for (Path root : List.of(missing, file)) {
            var effective = ServeCommand.Effective.resolve(
                    CliArgs.parse(new String[] {"serve", "--root", root.toString(), "--port", "0"}),
                    ChappeConfig.EMPTY);
            var refused = assertThrows(IllegalArgumentException.class, () -> server = ServeCommand.start(effective));
            assertEquals("static.root (or --root) is not a directory: " + root, refused.getMessage());
        }
    }

    private static ChappeConfig staticConfig(Path root, String setting) {
        return ChappeConfig.from(YamlReader.parse("""
                static:
                  root: %s
                  %s
                """.formatted(root, setting)));
    }

    /** Starts {@code chappe serve} on a free port with {@code yaml} and {@code flags}. */
    private void serve(ChappeConfig yaml, String... flags) {
        var argv = new ArrayList<>(List.of("serve", "--port", "0"));
        argv.addAll(List.of(flags));
        server = ServeCommand.start(ServeCommand.Effective.resolve(CliArgs.parse(argv.toArray(String[]::new)), yaml));
    }

    private HttpResponse<String> get(String path) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + server.port() + path);
        HttpRequest req = HttpRequest.newBuilder().uri(uri).GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unused")
    private static Map<String, String> envOverride() {
        return Map.of(); // placeholder for future env override hook
    }

    @Test
    void theBuildIsExposedOnlyWhenAskedFor() {
        var serve = new String[] {"serve"};
        var yamlOn = ChappeConfig.from(YamlReader.parse("""
                server:
                  expose-build-info: true
                """));
        assertFalse(
                ServeCommand.Effective.resolve(CliArgs.parse(serve), ChappeConfig.EMPTY)
                        .exposeBuildInfo(),
                "off by default");
        assertTrue(
                ServeCommand.Effective.resolve(CliArgs.parse(serve), yamlOn).exposeBuildInfo(),
                "server.expose-build-info turns it on");
        assertFalse(
                ServeCommand.Effective.resolve(CliArgs.parse(new String[] {"serve", "--no-expose-build-info"}), yamlOn)
                        .exposeBuildInfo(),
                "the flag wins over the YAML");
    }
}
