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
package io.vidocq.runtime.extensions.essentials.devconsole;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The actions of a dev boot whose console listens on an address that is not a loopback one. There, the {@code Host}
 * check lets in any IP address, and a client that is no browser sets whatever {@code Origin} it likes: the snapshot,
 * which needs no credential, and the page must not hand it a credential that runs an action. Actions are off until
 * {@value DevConsoleSettings#SECRET_KEY} is set, then need that secret instead of the token.
 */
class ConsoleActionsOnTheNetworkTest {

    /** What a peer of the network writes: the console's address on the network, and the matching origin. */
    private static final String HOST = "192.168.1.20:8888";
    private static final String ORIGIN = "http://" + HOST;
    private static final String TOKEN = "3f".repeat(32);
    private static final String SECRET = "correct horse battery staple";
    private static final long NOW = 1_789_740_602_114L;

    private final TestPanels.ActionPanel panel = new TestPanels.ActionPanel();
    private final Handler page = request -> Response.builder().status(StatusCode.OK).body("<!doctype html>").build();
    private LogRecords log;
    private Snapshot snapshot;
    private ConsoleHandler handler;

    @BeforeEach
    void records() {
        log = new LogRecords(DevConsoleExtension.LOGGER_NAME);
    }

    @AfterEach
    void release() {
        panel.release.countDown();
        log.close();
    }

    /** A dev boot listening on {@code host}, with {@code secret} configured or not. */
    private void dev(String host, String secret) {
        HostGuard guard = new HostGuard(host);
        ConsoleActions actions = new ConsoleActions(TOKEN, guard.openToTheNetwork(), secret, () -> NOW,
                Duration.ofSeconds(5));
        FakeReportView report = FakeReportView.of(panel);
        snapshot = new Snapshot("7f3a91c04be2d810", "0.4.0-TEST", () -> Optional.of(report), List.of(), () -> NOW,
                actions);
        handler = new ConsoleHandler(guard, () -> 8888, snapshot, page);
    }

    private static String body(Response response) throws IOException {
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The {@code console} member of the snapshot, as a client at {@code host} reads it. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> consoleRead(String host) throws Exception {
        Response response = handler.handle(FakeRequest.get(ConsoleHandler.SNAPSHOT_PATH, host));
        assertEquals(200, response.status().code());
        return (Map<String, Object>) Json.object(body(response)).get("console");
    }

    /** An action request with the headers of a client that is no browser: its own origin, JSON, and {@code extra}. */
    private Response post(String host, String origin, Map<String, String> extra) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Origin", origin);
        headers.putAll(extra);
        return handler.handle(FakeRequest.post("/api/action/acme-actions/clear", host, headers, "{}"));
    }

    private List<String> refusals() {
        return log.messages(Level.WARNING).stream().filter(m -> m.contains(ConsoleActions.CROSS_SITE)).toList();
    }

    // ----------------------------------------------------------------------------------- open to the network

    @Test
    void aPeerOfTheNetworkReadsNoTokenFromTheSnapshotAndRunsNothing() throws Exception {
        dev("0.0.0.0", null);

        Map<String, Object> console = consoleRead(HOST);
        Object read = console.get("actionToken");
        String document = body(handler.handle(FakeRequest.get("/", HOST)));
        Response response = post(HOST, ORIGIN,
                Map.of(ConsoleActions.TOKEN_HEADER, read == null ? TOKEN : (String) read));

        assertNull(read, "the snapshot hands no credential to whoever reaches the console");
        assertFalse(document.contains(TOKEN), "nor does the page");
        assertEquals(403, response.status().code(), body(response));
        assertEquals(List.of(), panel.runs);
    }

    @Test
    void withoutASecretTheActionsAreOffAndTheSnapshotSaysSo() throws Exception {
        dev("0.0.0.0", null);

        Map<String, Object> console = consoleRead(HOST);
        Response response = post(HOST, ORIGIN, Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));
        Response loopbackHost = post("127.0.0.1:8888", "http://127.0.0.1:8888",
                Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));

        assertEquals("off", console.get("actionAccess"));
        assertFalse(console.containsKey("actionToken"));
        assertEquals(403, response.status().code());
        assertTrue(body(response).contains(DevConsoleSettings.SECRET_KEY), "what the operator must set");
        assertEquals(403, loopbackHost.status().code(), "a Host any client may write proves nothing");
        assertEquals(List.of(), panel.runs);
        assertEquals(2, refusals().size(), "once per origin: " + refusals());
        assertTrue(refusals().getFirst().endsWith("origin 'http://192.168.1.20:8888': actions off on the network"),
                refusals().toString());
    }

    @Test
    void withASecretTheActionRunsForTheSecretOnly() throws Exception {
        dev("0.0.0.0", SECRET);

        Map<String, Object> console = consoleRead(HOST);
        Response token = post(HOST, ORIGIN, Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));
        Response wrong = post(HOST, ORIGIN, Map.of(ConsoleActions.SECRET_HEADER, SECRET + "!"));
        Response foreign = post(HOST, "https://evil.example.com", Map.of(ConsoleActions.SECRET_HEADER, SECRET));
        assertEquals(List.of(), panel.runs);
        Response ran = post(HOST, ORIGIN, Map.of(ConsoleActions.SECRET_HEADER, SECRET));

        assertEquals("secret", console.get("actionAccess"));
        assertFalse(console.containsKey("actionToken"), "the secret, never in the snapshot, replaces the token");
        assertEquals(403, token.status().code(), "the per-boot token alone is no credential here");
        assertEquals(403, wrong.status().code());
        assertEquals(403, foreign.status().code(), "the origin is still checked");
        assertEquals(200, ran.status().code(), body(ran));
        assertEquals(List.of(Map.of()), panel.runs);
        assertTrue(log.messages().stream().noneMatch(m -> m.contains(SECRET)), "the secret is never logged");
    }

    @Test
    void aHostNameOtherThanLocalhostCountsAsTheNetworkEvenWhenItResolvesToTheLoopback() throws Exception {
        // the name is read from the text alone, never resolved: an alias in the hosts file proves nothing
        dev("localhost.localdomain", null);

        Map<String, Object> console = consoleRead("localhost.localdomain:8888");
        Response response = post("localhost.localdomain:8888", "http://localhost.localdomain:8888",
                Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));

        assertEquals("off", console.get("actionAccess"));
        assertFalse(console.containsKey("actionToken"));
        assertEquals(403, response.status().code());
        assertEquals(List.of(), panel.runs);
    }

    @Test
    void aSecretIsComparedWhoeverItsLength() {
        ConsoleActions actions = new ConsoleActions(TOKEN, true, SECRET, () -> NOW, Duration.ofSeconds(5));

        assertTrue(actions.secretMatches(SECRET));
        assertFalse(actions.secretMatches(null));
        assertFalse(actions.secretMatches(""));
        assertFalse(actions.secretMatches(SECRET.substring(1)));
        assertFalse(actions.secretMatches(SECRET + SECRET));
    }

    // ----------------------------------------------------------------------------------- the loopback, unchanged

    @Test
    void onTheLoopbackThePageReadsTheTokenAndRunsTheActionWithNoSecret() throws Exception {
        dev("127.0.0.1", SECRET);

        Map<String, Object> console = consoleRead("127.0.0.1:8888");
        String document = body(handler.handle(FakeRequest.get("/", "127.0.0.1:8888")));
        Response ran = post("127.0.0.1:8888", "http://127.0.0.1:8888", Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));

        assertEquals("token", console.get("actionAccess"));
        assertFalse(console.containsKey("actionToken"), "the snapshot never carries it");
        assertTrue(document.contains("<meta name=\"vidocq-console-token\" content=\"" + TOKEN + "\">"), document);
        assertEquals(200, ran.status().code(), body(ran));
        assertEquals(List.of(Map.of()), panel.runs);
    }

    @Test
    void localhostIsALoopbackHostToo() throws Exception {
        dev("localhost", null);

        Map<String, Object> console = consoleRead("localhost:8888");
        Response ran = post("localhost:8888", "http://localhost:8888", Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));

        assertEquals("token", console.get("actionAccess"));
        assertEquals(200, ran.status().code(), body(ran));
    }
}
