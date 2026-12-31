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
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The console's page, its HTML document: on the loopback of a dev boot, the only place the action token is handed
 * out. The snapshot, which any client of the console reads, never carries it; the document carries it in a
 * {@code <meta>} element, only to a page load, and with headers that keep it out of a cache and out of a frame.
 */
class ConsoleDocumentTest {

    private static final String LOOPBACK = "127.0.0.1:8888";
    private static final String NETWORK = "192.168.1.20:8888";
    private static final String TOKEN = "3f".repeat(32);
    private static final String SECRET = "correct horse battery staple";
    private static final long NOW = 1_789_740_602_114L;
    private static final Pattern TOKEN_META =
            Pattern.compile("<meta name=\"vidocq-console-token\" content=\"([0-9a-f]+)\">");
    /** The element itself, which a page with no token to hand out does not have. */
    private static final String NO_META = "<meta name=\"" + ConsoleDocument.TOKEN_META + "\"";

    private final TestPanels.ActionPanel panel = new TestPanels.ActionPanel();
    private final List<String> served = new ArrayList<>();
    private final Handler page = request -> {
        served.add(request.pathInfo());
        return Response.builder().status(StatusCode.OK).header("Content-Type", "text/javascript")
                .body("export {};").build();
    };
    private ConsoleHandler handler;

    @AfterEach
    void release() {
        panel.release.countDown();
    }

    /** A dev boot listening on {@code host}, with {@code secret} configured or not. */
    private void dev(String host, String secret) {
        HostGuard guard = new HostGuard(host);
        ConsoleActions actions = new ConsoleActions(TOKEN, guard.openToTheNetwork(), secret, () -> NOW,
                Duration.ofSeconds(5));
        FakeReportView report = FakeReportView.of(panel);
        Snapshot snapshot = new Snapshot("7f3a91c04be2d810", "0.4.0-TEST", () -> Optional.of(report), List.of(),
                () -> NOW, actions);
        handler = new ConsoleHandler(guard, () -> 8888, snapshot, page);
    }

    private static String body(Response response) throws IOException {
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Response load(String path, String host, Map<String, String> headers) throws Exception {
        return handler.handle(new FakeRequest(HttpMethod.GET, path, host, Map.of(), headers, ""));
    }

    /** The page as a browser loads it, a top-level navigation. */
    private Response navigate(String host) throws Exception {
        return load("/", host, Map.of("Sec-Fetch-Dest", "document", "Sec-Fetch-Mode", "navigate"));
    }

    private Response post(String host, Map<String, String> extra) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Origin", "http://" + host);
        headers.putAll(extra);
        return handler.handle(FakeRequest.post("/api/action/acme-actions/clear", host, headers, "{}"));
    }

    // ----------------------------------------------------------------------------------- the snapshot

    @Test
    void theSnapshotNeverCarriesTheToken() throws Exception {
        dev("127.0.0.1", null);

        String snapshot = body(handler.handle(FakeRequest.get(ConsoleHandler.SNAPSHOT_PATH, LOOPBACK)));

        assertTrue(snapshot.contains("\"actionAccess\":\"token\""), snapshot);
        assertFalse(snapshot.contains("actionToken"), snapshot);
        assertFalse(snapshot.contains(TOKEN), "whoever reads the snapshot learns no credential");
    }

    // ----------------------------------------------------------------------------------- the document

    @Test
    void thePageCarriesTheTokenNoCacheKeepsAndNoFrameShows() throws Exception {
        dev("127.0.0.1", null);

        Response response = navigate(LOOPBACK);
        String document = body(response);
        Matcher meta = TOKEN_META.matcher(document);

        assertEquals(200, response.status().code());
        assertTrue(meta.find(), document);
        assertEquals(TOKEN, meta.group(1));
        assertTrue(document.contains("<script type=\"module\" src=\"console.js\"></script>"), "the console's page");
        assertEquals("text/html; charset=utf-8", response.headers().firstOrNull("Content-Type"));
        assertEquals("no-store", response.headers().firstOrNull("Cache-Control"));
        assertEquals("DENY", response.headers().firstOrNull("X-Frame-Options"));
        String policy = response.headers().firstOrNull("Content-Security-Policy");
        assertTrue(policy.startsWith("default-src 'self'"), policy);
        assertTrue(policy.contains("frame-ancestors 'none'"), policy);
        assertTrue(policy.contains("base-uri 'none'"), policy);
        assertEquals("nosniff", response.headers().firstOrNull("X-Content-Type-Options"));
        assertEquals("no-referrer", response.headers().firstOrNull("Referrer-Policy"));
        assertTrue(response.headers().all("ETag").isEmpty(), "nothing to revalidate a stored copy with");
        assertTrue(response.headers().all("Last-Modified").isEmpty());
        assertEquals(List.of(), served, "the document is the console's own, not a static file");
    }

    @Test
    void theIndexFileIsTheSameDocument() throws Exception {
        dev("127.0.0.1", null);

        Response response = load("/index.html", LOOPBACK, Map.of());

        assertEquals(200, response.status().code());
        assertTrue(body(response).contains(TOKEN));
        assertEquals("no-store", response.headers().firstOrNull("Cache-Control"));
        assertEquals(List.of(), served);
    }

    @Test
    void aClientThatSendsNoFetchMetadataStillLoadsThePage() throws Exception {
        // an older browser, or a program: the Host check is what lets it in, as before
        dev("127.0.0.1", null);

        Response response = load("/", LOOPBACK, Map.of());

        assertEquals(200, response.status().code());
        assertTrue(body(response).contains(TOKEN));
    }

    @Test
    void aRequestThatIsNoPageLoadGetsNoDocument() throws Exception {
        dev("127.0.0.1", null);

        for (Map<String, String> headers : List.of(
                Map.of("Sec-Fetch-Dest", "empty", "Sec-Fetch-Mode", "cors"),
                Map.of("Sec-Fetch-Dest", "empty", "Sec-Fetch-Mode", "same-origin"),
                Map.of("Sec-Fetch-Dest", "iframe", "Sec-Fetch-Mode", "navigate"),
                Map.of("Sec-Fetch-Dest", "document", "Sec-Fetch-Mode", "no-cors"),
                Map.of("Sec-Fetch-Dest", "script"),
                Map.of("Sec-Fetch-Mode", "cors"))) {
            Response response = load("/", LOOPBACK, headers);
            String text = body(response);

            assertEquals(403, response.status().code(), headers.toString());
            assertFalse(text.contains(TOKEN), headers.toString());
            assertEquals("no-store", response.headers().firstOrNull("Cache-Control"), headers.toString());
        }
        assertEquals(List.of(), served);
    }

    @Test
    void aForeignHostGetsNoDocument() throws Exception {
        dev("127.0.0.1", null);

        Response response = navigate("evil.example.com:8888");

        assertEquals(403, response.status().code());
        assertFalse(body(response).contains(TOKEN));
    }

    @Test
    void headAnswersTheDocumentsHeaders() throws Exception {
        dev("127.0.0.1", null);

        Response response = handler.handle(new FakeRequest(HttpMethod.HEAD, "/", LOOPBACK));

        assertEquals(200, response.status().code());
        assertEquals("no-store", response.headers().firstOrNull("Cache-Control"));
        assertEquals("DENY", response.headers().firstOrNull("X-Frame-Options"));
    }

    @Test
    void theOtherFilesOfThePageAreStillStaticFiles() throws Exception {
        dev("127.0.0.1", null);

        Response script = load("/console.js", LOOPBACK, Map.of("Sec-Fetch-Dest", "script"));

        assertEquals(200, script.status().code());
        assertEquals(List.of("/console.js"), served);
        assertFalse(body(script).contains(TOKEN));
    }

    // ----------------------------------------------------------------------------------- the action

    @Test
    void anActionRunsWithTheTokenOfThePageAndOnlyWithIt() throws Exception {
        dev("127.0.0.1", null);

        Matcher meta = TOKEN_META.matcher(body(navigate(LOOPBACK)));
        assertTrue(meta.find());
        Response without = post(LOOPBACK, Map.of());
        Response wrong = post(LOOPBACK, Map.of(ConsoleActions.TOKEN_HEADER, "0".repeat(64)));
        assertEquals(List.of(), panel.runs);
        Response ran = post(LOOPBACK, Map.of(ConsoleActions.TOKEN_HEADER, meta.group(1)));

        assertEquals(403, without.status().code());
        assertEquals(403, wrong.status().code());
        assertEquals(200, ran.status().code(), body(ran));
        assertEquals(List.of(Map.of()), panel.runs);
    }

    // ----------------------------------------------------------------------------------- no token to hand out

    @Test
    void onTheNetworkThePageCarriesNoTokenAndTheSecretStillRunsTheAction() throws Exception {
        dev("0.0.0.0", SECRET);

        String document = body(navigate(NETWORK));
        Response token = post(NETWORK, Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));
        Response ran = post(NETWORK, Map.of(ConsoleActions.SECRET_HEADER, SECRET));

        assertFalse(document.contains(NO_META), document);
        assertFalse(document.contains(TOKEN));
        assertTrue(document.contains("console.js"), "the page itself is served");
        assertEquals(403, token.status().code());
        assertEquals(200, ran.status().code(), body(ran));
        assertEquals(List.of(Map.of()), panel.runs);
    }

    @Test
    void onTheNetworkWithoutASecretThePageCarriesNoToken() throws Exception {
        dev("0.0.0.0", null);

        String document = body(navigate(NETWORK));
        Response refused = post(NETWORK, Map.of(ConsoleActions.TOKEN_HEADER, TOKEN));

        assertFalse(document.contains(TOKEN));
        assertEquals(403, refused.status().code());
        assertEquals(List.of(), panel.runs);
    }

    @Test
    void outsideADevLaunchThePageCarriesNoToken() throws Exception {
        Snapshot prod = new Snapshot("7f3a91c04be2d810", "0.4.0-TEST", Optional::empty, List.of(), () -> NOW);
        handler = new ConsoleHandler(new HostGuard("127.0.0.1"), () -> 8888, prod, page);

        Response response = navigate(LOOPBACK);
        String document = body(response);

        assertEquals(200, response.status().code());
        assertFalse(document.contains(NO_META), document);
        assertEquals("no-store", response.headers().firstOrNull("Cache-Control"));
    }

    @Test
    void aDevReloadKeepsTheTokenOfTheJvmSoAnOpenPageKeepsWorking() {
        ConsoleMemory memory = new ConsoleMemory();

        String first = memory.actionToken();
        String second = memory.actionToken();

        assertTrue(first.matches("[0-9a-f]{64}"), first);
        assertEquals(first, second, "the page holds the token it was loaded with");
        assertNotEquals(first, new ConsoleMemory().actionToken(), "another JVM, another token");
    }

    // ----------------------------------------------------------------------------------- no template

    @Test
    void aTemplateIsReadWhenItHasAHeadOnly() {
        assertEquals("<html><head></head></html>", ConsoleDocument.read(stream("<html><head></head></html>")));
        assertNull(ConsoleDocument.read(null), "a resource missing from the module");
        assertNull(ConsoleDocument.read(stream("<!doctype html><p>no head")), "nowhere to put the token");
        assertNull(ConsoleDocument.read(new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("unreadable");
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                throw new IOException("unreadable");
            }
        }), "a resource that cannot be read");
    }

    @Test
    void withoutATemplateThePageFailsClosedWithNoToken() throws Exception {
        dev("127.0.0.1", null);
        ConsoleActions actions = new ConsoleActions(TOKEN, () -> NOW, Duration.ofSeconds(5));

        Response response = ConsoleDocument.serve(new FakeRequest(HttpMethod.GET, "/", LOOPBACK), actions, null);
        String text = body(response);

        assertEquals(500, response.status().code());
        assertFalse(text.contains(TOKEN), text);
        assertEquals("no-store", response.headers().firstOrNull("Cache-Control"));
        assertEquals(200, navigate(LOOPBACK).status().code(), "the module's own template is there");
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
