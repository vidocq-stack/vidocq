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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A request body that ends before its framing says it does (the client closed its side, a fixed-length or a chunked
 * body) is the client's failure: when the failed read escapes the handler, as is or wrapped, the request is answered
 * {@code 400} and logged at {@code DEBUG}. It used to be a {@code 500} with a {@code WARNING} and its stack trace, once
 * per request, so a client that drops its connections filled the logs (BUG-20261209-120).
 */
class BodyCutShortTest {

    private Server server;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .post(
                        "/cut/fixed",
                        req -> Response.ok(req.body().asInputStream().readAllBytes().length + ""))
                .post(
                        "/cut/chunked",
                        req -> Response.ok(req.body().asInputStream().readAllBytes().length + ""))
                .post("/cut/wrapped", req -> {
                    try {
                        return Response.ok(req.body().asInputStream().readAllBytes().length + "");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .post("/cut/caught-then-failed", req -> {
                    try {
                        req.body().asInputStream().readAllBytes();
                    } catch (IOException _) {
                        // the application handles the cut body, then fails on its own
                    }
                    throw new IllegalStateException("a bug of the application");
                })
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
            delimiter = ';',
            value = {
                "/cut/fixed; Content-Length: 10; Hello",
                "/cut/wrapped; Content-Length: 10; Hello",
                "/cut/chunked; Transfer-Encoding: chunked; 5\\r\\nHel",
                "/cut/chunked; Transfer-Encoding: chunked; 5\\r\\nHello\\r\\n"
            })
    void aBodyCutShortIsA400LoggedAtDebug(String path, String framing, String body) throws IOException {
        String response = sendThenHalfClose(path, framing, body.replace("\\r\\n", "\r\n"));

        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertTrue(response.toLowerCase(java.util.Locale.ROOT).contains("\r\nconnection: close\r\n"), response);
        assertTrue(warningsAbout(path).isEmpty(), () -> "no WARNING for a client's cut body: " + warningsAbout(path));
    }

    /** A handler that caught the failed read, then failed for another reason, has a bug of its own: 500, logged. */
    @Test
    void anUnrelatedFailureAfterACutBodyIsStillA500() throws IOException {
        String path = "/cut/caught-then-failed";
        String response = sendThenHalfClose(path, "Content-Length: 10", "Hello");

        assertTrue(response.startsWith("HTTP/1.1 500 "), response);
        assertFalse(warningsAbout(path).isEmpty(), "the failure of the application is logged at WARNING");
    }

    private static List<CapturingLoggerFinder.Entry> warningsAbout(String path) {
        return CapturingLoggerFinder.RECORDS.stream()
                .filter(r -> r.level() == System.Logger.Level.WARNING)
                .filter(r -> r.message() != null && r.message().contains(path))
                .toList();
    }

    /**
     * Sends the head and part of the body, half-closes, and reads the response up to the server's close. The server
     * has read every byte sent once it answers: no reset can destroy the response.
     */
    private String sendThenHalfClose(String path, String framing, String body) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            var out = socket.getOutputStream();
            out.write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\n" + framing + "\r\n\r\n" + body)
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            socket.shutdownOutput();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
