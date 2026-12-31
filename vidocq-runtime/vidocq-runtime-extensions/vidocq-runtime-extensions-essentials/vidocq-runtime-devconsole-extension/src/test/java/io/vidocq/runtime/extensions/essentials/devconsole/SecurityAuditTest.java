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

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The action requests the dev console refuses, each one line of the security audit log (ADR 0002). */
class SecurityAuditTest {

    private static final String TOKEN = "3f".repeat(32);
    private static final String SECRET = "correct horse battery staple";
    private static final String PATH = "/api/action/acme-actions/clear";

    private final TestPanels.ActionPanel panel = new TestPanels.ActionPanel();
    private final Handler page = request -> Response.builder().status(StatusCode.OK).body("<!doctype html>").build();
    private LogRecords audit;
    private ConsoleHandler handler;

    @BeforeEach
    void records() {
        audit = new LogRecords(SecurityAudit.LOGGER_NAME);
    }

    @AfterEach
    void release() {
        panel.release.countDown();
        audit.close();
    }

    private void boot(String listenOn, String secret) {
        HostGuard guard = new HostGuard(listenOn);
        ConsoleActions actions = new ConsoleActions(TOKEN, guard.openToTheNetwork(), secret, () -> 0L,
                Duration.ofSeconds(5));
        Snapshot snapshot = new Snapshot("7f3a91c04be2d810", "0.4.0-TEST", () -> Optional.of(FakeReportView.of(panel)),
                List.of(), () -> 0L, actions);
        handler = new ConsoleHandler(guard, () -> 8888, snapshot, page);
    }

    private int post(String host, String origin, Map<String, String> extra) throws Exception {
        Map<String, String> headers = new HashMap<>(extra);
        headers.put("Content-Type", "application/json");
        headers.put("Origin", origin);
        return handler.handle(FakeRequest.post(PATH, host, headers, "{}")).status().code();
    }

    private static String refused(String mechanism, String reason) {
        return "event=devconsole.action outcome=denied mechanism=" + mechanism + " user=- remote=127.0.0.1 uri=" + PATH
                + " reason=" + reason;
    }

    @Test
    void onTheLoopbackEveryRefusedRequestIsLoggedWithoutWhatItCarried() throws Exception {
        boot("127.0.0.1", null);
        String host = "127.0.0.1:8888";
        String origin = "http://" + host;

        assertEquals(403, post(host, origin, Map.of()));
        assertEquals(403, post(host, origin, Map.of(ConsoleActions.TOKEN_HEADER, "not-the-token")));
        assertEquals(403, post(host, origin, Map.of(ConsoleActions.TOKEN_HEADER, "not-the-token")));
        assertEquals(403, post(host, "https://evil.example.com", Map.of(ConsoleActions.TOKEN_HEADER, TOKEN)));
        assertEquals(200, post(host, origin, Map.of(ConsoleActions.TOKEN_HEADER, TOKEN)));

        assertEquals(List.of(refused("token", "missing-credential"), refused("token", "wrong-credential"),
                refused("token", "wrong-credential"), refused("token", "foreign-origin")),
                audit.messages(Level.WARNING), "each one, not once per origin as VIDOCQ-DEVC-006");
        assertFalse(String.join("\n", audit.messages()).contains("not-the-token"));
        assertEquals(List.of(), audit.messages(Level.INFO));
    }

    @Test
    void aValueIsEscaped() {
        assertEquals("-", SecurityAudit.field(null));
        assertEquals("/api/action/a/b", SecurityAudit.field("/api/action/a/b"));
        assertEquals("\"a b\\\"c\\u000d\\u000a\\u2028\u00e9\"",
                SecurityAudit.field("a b\"c\r\n" + (char) 0x2028 + (char) 0xe9));
    }

    @Test
    void openToTheNetworkARefusalNamesWhatTheBootAsksFor() throws Exception {
        String host = "192.168.1.20:8888";
        String origin = "http://" + host;
        boot("0.0.0.0", null);
        post(host, origin, Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));
        boot("0.0.0.0", SECRET);
        post(host, origin, Map.of(ConsoleActions.SECRET_HEADER, SECRET + "!"));

        assertEquals(List.of(refused("off", "actions-off"), refused("secret", "wrong-credential")),
                audit.messages(Level.WARNING));
        assertFalse(String.join("\n", audit.messages()).contains(SECRET));
    }
}
