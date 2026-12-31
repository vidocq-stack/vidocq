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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What a client can make the server log through a request path. A malformed percent escape in a path segment a route
 * captures is the client's error: 400, and nothing logged, where the router threw out of {@code URLDecoder} and each
 * request, pipelined or on a new stream, wrote a WARNING with its raw path and a stack trace. The line of a handler
 * that fails carries its path and the failure's message escaped and cut, and no stack trace at WARNING: the trace
 * goes to DEBUG.
 */
@Timeout(60)
class HandlerFailureLogTest {

    private static final String H1_LOGGER = "io.vidocq.transport.chappe.http.HttpConnection";
    private static final String H2_LOGGER = "io.vidocq.transport.chappe.http.h2.Http2Connection";

    private final AtomicInteger userCalls = new AtomicInteger();
    private Server server;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .get("/users/{id}", req -> {
                    userCalls.incrementAndGet();
                    return Response.ok("user:" + req.pathParams().get("id"));
                })
                .get("/boom/{x}", _ -> {
                    throw new IllegalStateException("handler failed on purpose");
                })
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void pipelinedMalformedEscapesAreAnswered400AndNotLogged() throws IOException {
        int before = CapturingLoggerFinder.RECORDS.size();
        var pipeline = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            pipeline.append("GET /users/%zz").append(i).append(" HTTP/1.1\r\nHost: localhost\r\n\r\n");
        }
        pipeline.append("GET /users/42 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");

        List<int[]> statuses = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(pipeline.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var in = new BufferedInputStream(socket.getInputStream());
            for (int i = 0; i < 6; i++) {
                String[] head = readHead(in);
                int space = head[0].indexOf(' ');
                statuses.add(new int[] {Integer.parseInt(head[0].substring(space + 1, space + 4))});
                bodies.add(readBody(in, head));
            }
        }

        for (int i = 0; i < 5; i++) assertEquals(400, statuses.get(i)[0], "request " + i);
        assertEquals(200, statuses.get(5)[0], "the connection still serves");
        assertEquals("user:42", bodies.get(5));
        assertEquals(1, userCalls.get(), "no handler ran for a malformed escape");
        assertNothingLoggedAbove(before, "%zz");
    }

    @Test
    void aMalformedEscapeOverHttp2IsAnswered400AndNotLogged() throws IOException {
        int before = CapturingLoggerFinder.RECORDS.size();
        try (var h2 = H2TestConnection.open(server.port())) {
            for (int stream = 1; stream <= 9; stream += 2) {
                h2.headers(stream, true, H2TestConnection.requestHeaders("GET", "/users/%zz" + stream));
                h2.flush();
                assertEquals("400", h2.reply(stream).status(), "stream " + stream);
            }
        }
        assertEquals(0, userCalls.get(), "no handler ran for a malformed escape");
        assertNothingLoggedAbove(before, "%zz");
    }

    @Test
    void theFailureOfAHandlerOverHttp1LogsItsPathEscapedAndCut() throws IOException {
        // A path refuses the control bytes of ASCII, not those above 0x7F: 0x9B is the CSI of an 8-bit terminal.
        String segment = "\u009b2Jé" + "a".repeat(1_000);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream()
                    .write(("GET /boom/" + segment + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            String[] head = readHead(new BufferedInputStream(socket.getInputStream()));
            assertTrue(head[0].contains(" 500 "), head[0]);
        }
        assertEscapedFailureLine(H1_LOGGER);
    }

    @Test
    void theFailureOfAHandlerOverHttp2LogsItsPathEscapedAndCut() throws IOException {
        String segment = "\u009b2Jé" + "a".repeat(1_000);
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, H2TestConnection.requestHeaders("GET", "/boom/" + segment));
            h2.flush();
            assertEquals("500", h2.reply(1).status());
        }
        assertEscapedFailureLine(H2_LOGGER);
    }

    /**
     * The failure of {@code /boom/...} logged by {@code logger}: one WARNING line, the path escaped (no control
     * character) and cut, no stack trace; the stack trace at DEBUG.
     */
    private static void assertEscapedFailureLine(String logger) {
        var debug = await(logger, System.Logger.Level.DEBUG);
        assertNotNull(debug.thrown(), "the stack trace goes to DEBUG");
        assertEquals("handler failed on purpose", debug.thrown().getMessage());
        assertClean(debug.message());

        var warnings = records(logger, System.Logger.Level.WARNING);
        for (var warning : warnings) {
            assertNull(warning.thrown(), "no stack trace at WARNING");
            assertClean(warning.message());
            assertTrue(warning.message().contains("java.lang.IllegalStateException"), warning.message());
            assertTrue(
                    warning.message().contains("java.lang.IllegalStateException: handler failed on purpose"),
                    "the failure's class and message: " + warning.message());
        }
    }

    private static void assertClean(String line) {
        assertTrue(line.contains("/boom/"), line);
        assertTrue(line.length() < 1_000, "bounded, length " + line.length());
        assertTrue(line.contains("..."), "cut: " + line);
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            assertTrue(
                    c >= 0x20 && c < 0x7F, () -> String.format(Locale.ROOT, "raw char \\u%04x in %s", (int) c, line));
        }
        assertTrue(line.contains("\\x9b2J\\xe9"), "bytes above 0x7F escaped: " + line);
    }

    private static CapturingLoggerFinder.Entry await(String logger, System.Logger.Level level) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (var r : records(logger, level)) {
                if (r.message().contains("/boom/")) return r;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        throw new AssertionError("no " + level + " line of /boom/ by " + logger);
    }

    private static List<CapturingLoggerFinder.Entry> records(String logger, System.Logger.Level level) {
        return CapturingLoggerFinder.RECORDS.stream()
                .filter(r -> logger.equals(r.logger()) && r.level() == level && r.message() != null)
                .filter(r -> r.message().contains("/boom/"))
                .toList();
    }

    /** No record from index {@code from} on names {@code fragment} or carries a stack trace of the router's decode. */
    private static void assertNothingLoggedAbove(int from, String fragment) {
        // Leave the handler threads a moment to log, should they.
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
        var records = CapturingLoggerFinder.RECORDS;
        for (int i = from; i < records.size(); i++) {
            var r = records.get(i);
            boolean names = r.message() != null && r.message().contains(fragment);
            boolean decodeTrace = r.thrown() instanceof IllegalArgumentException
                    && String.valueOf(r.thrown().getMessage()).contains("escape");
            assertFalse(names || decodeTrace, "logged: " + r);
        }
    }

    /** The status line, then the header lines, up to the empty line. */
    private static String[] readHead(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        var line = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b < 0) throw new IOException("connection closed in a response head: " + lines);
            if (b == '\n') {
                String text = line.toString(StandardCharsets.ISO_8859_1).stripTrailing();
                line.reset();
                if (text.isEmpty()) return lines.toArray(String[]::new);
                lines.add(text);
            } else {
                line.write(b);
            }
        }
    }

    private static String readBody(InputStream in, String[] head) throws IOException {
        int length = 0;
        for (String h : head) {
            if (h.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                length =
                        Integer.parseInt(h.substring("content-length:".length()).strip());
            }
        }
        return new String(in.readNBytes(length), StandardCharsets.ISO_8859_1);
    }
}
