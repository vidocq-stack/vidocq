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
import java.util.List;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.cli.yaml.YamlReader;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The proxies whose forwarding headers the access log of {@code chappe serve} believes: none by default,
 * {@code --trusted-proxies} or {@code logging.trusted-proxies}, a list of CIDRs.
 */
class TrustedProxiesTest {

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    private static ServeCommand.Effective resolve(ChappeConfig yaml, String... flags) {
        var argv = new java.util.ArrayList<>(List.of("serve"));
        argv.addAll(List.of(flags));
        return ServeCommand.Effective.resolve(CliArgs.parse(argv.toArray(String[]::new)), yaml);
    }

    @Test
    void noProxyIsTrustedByDefault() {
        assertEquals(List.of(), resolve(ChappeConfig.EMPTY).trustedProxies());
    }

    @Test
    void theFlagTakesACommaSeparatedListOfCidrs() {
        assertEquals(
                List.of("10.0.0.0/8", "192.168.1.7"),
                resolve(ChappeConfig.EMPTY, "--trusted-proxies", " 10.0.0.0/8, ,192.168.1.7 ")
                        .trustedProxies());
        assertEquals(
                List.of("10.0.0.0/8", "192.168.1.7"),
                CliArgs.parse(new String[] {"serve", "--trusted-proxies", "10.0.0.0/8,192.168.1.7"})
                        .trustedProxies());
        assertEquals(null, CliArgs.parse(new String[] {"serve"}).trustedProxies());
    }

    @Test
    void theYamlTakesAListOrACommaSeparatedString() {
        var list = ChappeConfig.from(YamlReader.parse("""
                logging:
                  trusted-proxies: [10.0.0.0/8, "fd00::/8"]
                """));
        var text = ChappeConfig.from(YamlReader.parse("""
                logging:
                  trusted-proxies: 10.0.0.0/8, fd00::/8
                """));

        assertEquals(List.of("10.0.0.0/8", "fd00::/8"), resolve(list).trustedProxies());
        assertEquals(List.of("10.0.0.0/8", "fd00::/8"), resolve(text).trustedProxies());
    }

    @Test
    void theFlagReplacesTheYaml() {
        var yaml = ChappeConfig.from(YamlReader.parse("""
                logging:
                  trusted-proxies: [10.0.0.0/8]
                """));

        assertEquals(
                List.of("172.16.0.0/12"),
                resolve(yaml, "--trusted-proxies", "172.16.0.0/12").trustedProxies());
        assertEquals(List.of(), resolve(yaml, "--trusted-proxies", "").trustedProxies());
        assertEquals(List.of("10.0.0.0/8"), resolve(yaml).trustedProxies());
    }

    @Test
    void anInvalidCidrStopsTheStartNamingTheSetting() {
        var e = assertThrows(
                IllegalArgumentException.class, () -> resolve(ChappeConfig.EMPTY, "--trusted-proxies", "10.0.0/x"));
        assertTrue(e.getMessage().contains("--trusted-proxies"), e.getMessage());
        assertTrue(e.getMessage().contains("10.0.0/x"), e.getMessage());
    }

    @Test
    void anInvalidCidrOfTheYamlNamesTheKey() {
        var yaml = ChappeConfig.from(YamlReader.parse("""
                logging:
                  trusted-proxies: [10.0.0.0/33]
                """));

        var e = assertThrows(IllegalArgumentException.class, () -> resolve(yaml));
        assertTrue(
                e.getMessage().startsWith("logging.trusted-proxies is a comma-separated list of CIDRs"),
                e.getMessage());
    }

    @Test
    void theFlagNeedsAValue() {
        var e = assertThrows(
                IllegalArgumentException.class, () -> CliArgs.parse(new String[] {"serve", "--trusted-proxies"}));
        assertEquals("missing value for --trusted-proxies", e.getMessage());
    }

    @Test
    void theHelpNamesTheFlag() {
        assertTrue(CliArgs.helpText().contains("--trusted-proxies"));
    }

    @Test
    void theAccessLogBelievesTheForwardedAddressOfADeclaredProxyOnly(@TempDir Path tmp) throws Exception {
        Path docroot = Files.createDirectory(tmp.resolve("site"));
        Files.writeString(docroot.resolve("index.html"), "home");

        String believed = loggedLine(docroot, "--trusted-proxies", "127.0.0.0/8");
        String ignored = loggedLine(docroot);

        assertTrue(believed.startsWith("203.0.113.9 - "), believed);
        assertTrue(ignored.startsWith("127.0.0.1 - "), ignored);
    }

    /** The access log line of one request that carries an {@code X-Forwarded-For}, from the loopback. */
    private String loggedLine(Path docroot, String... flags) throws Exception {
        var argv = new java.util.ArrayList<>(
                List.of("serve", "--root", docroot.toString(), "--port", "0", "--access-log"));
        argv.addAll(List.of(flags));
        var eff = ServeCommand.Effective.resolve(CliArgs.parse(argv.toArray(String[]::new)), ChappeConfig.EMPTY);
        PrintStream stdout = System.out;
        var captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try (var _ = (AutoCloseable) () -> {
            System.setOut(stdout);
            server.stop();
            server = null;
        }) {
            server = ServeCommand.start(eff);
            var request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + server.port() + "/index.html"))
                    .header("X-Forwarded-For", "203.0.113.9")
                    .GET()
                    .build();
            HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        }
        return captured.toString(StandardCharsets.UTF_8).strip();
    }
}
