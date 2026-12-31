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

import static io.vidocq.transport.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.tests.ChaosServer.Transport;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The limits of a request, on a connection: the header count, and the header, body and trailer limits over TLS. */
class LimitsOverTheWireTest {

    private static final int MAX_BODY = 1024;
    private static final int MAX_HEAD = 1024;
    private static final String CHUNKED = "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n";

    private final AtomicInteger served = new AtomicInteger();

    @ParameterizedTest
    @EnumSource(names = {"H1", "H1_TLS"})
    void aRequestOfOneHundredHeadersIsServedAndOneMoreIsAnswered431(Transport transport) throws Exception {
        try (var server = start(transport, 8192)) {
            String ninetyNine = "X: 1\r\n".repeat(99); // with Host, one hundred
            assertStatus(server, 200, "GET / HTTP/1.1\r\nHost: localhost\r\n" + ninetyNine + "\r\n");
            assertStatus(server, 431, "GET / HTTP/1.1\r\nHost: localhost\r\n" + ninetyNine + "Y: 2\r\n\r\n");
            assertEquals(1, served.get(), "the handler must not see the refused request");
        }
    }

    @ParameterizedTest
    @EnumSource(names = "H1_TLS")
    void aBodyAnnouncedOverTheLimitIsAnswered413OverTls(Transport transport) throws Exception {
        try (var server = start(transport, MAX_HEAD)) {
            String head = "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + (MAX_BODY + 1) + "\r\n\r\n";
            assertStatus(server, 413, head);
            assertEquals(0, served.get());
        }
    }

    @ParameterizedTest
    @EnumSource(names = "H1_TLS")
    void aChunkedBodyOverTheLimitIsAnswered413OverTls(Transport transport) throws Exception {
        try (var server = start(transport, MAX_HEAD)) {
            assertStatus(server, 413, CHUNKED + "401\r\n" + "a".repeat(MAX_BODY + 1) + "\r\n0\r\n\r\n");
        }
    }

    @ParameterizedTest
    @EnumSource(names = "H1_TLS")
    void aTrailerSectionPastItsBoundsIsAnswered400OverTls(Transport transport) throws Exception {
        // A body limit that leaves room for the trailer sections: the head's bounds are what refuses them.
        try (var server = ChaosServer.start(
                transport,
                request -> Response.ok("read " + request.body().asInputStream().readAllBytes().length),
                b -> b.maxHeaderSize(MAX_HEAD))) {
            assertStatus(server, 400, CHUNKED + "0\r\n" + "X: 1\r\n".repeat(101) + "\r\n");
            assertStatus(server, 400, CHUNKED + "0\r\nX: " + "a".repeat(MAX_HEAD) + "\r\n\r\n");
        }
    }

    @ParameterizedTest
    @EnumSource(names = "H2_TLS")
    void aHeaderListOverTheLimitIsAnswered431OnItsStreamOverTls(Transport transport) throws Exception {
        try (var server = start(transport, MAX_HEAD);
                var client = server.connect()) {
            var h2 = ChaosServer.h2(client);
            // The limit is maxHeaderSize and 32 for each of 100 fields, the size HPACK counts.
            String[] fields = new String[2 * 8];
            for (int i = 0; i < fields.length; i += 2) {
                fields[i] = "x-" + i;
                fields[i + 1] = "a".repeat(120 * 5);
            }
            h2.headers(1, true, requestHeaders("GET", "/", fields));
            h2.flush();
            assertEquals("431", h2.reply(1).status());
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("200", h2.reply(3).status());
            assertEquals(1, served.get());
        }
    }

    @ParameterizedTest
    @EnumSource(names = "H2_TLS")
    void aBodyOverTheLimitIsAnswered413OnItsStreamOverTls(Transport transport) throws Exception {
        try (var server = start(transport, MAX_HEAD);
                var client = server.connect()) {
            var h2 = ChaosServer.h2(client);
            h2.headers(1, false, requestHeaders("POST", "/"));
            h2.data(1, false, new byte[MAX_BODY]);
            h2.data(1, false, new byte[1]);
            h2.flush();
            assertEquals("413", h2.reply(1).status());
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("200", h2.reply(3).status());
        }
    }

    private ChaosServer start(Transport transport, int maxHeaderSize) {
        return ChaosServer.start(
                transport,
                request -> {
                    var body = request.body().asInputStream().readAllBytes();
                    served.incrementAndGet();
                    return Response.ok("read " + body.length);
                },
                b -> b.maxRequestSize(MAX_BODY).maxHeaderSize(maxHeaderSize));
    }

    private static void assertStatus(ChaosServer server, int status, String request) throws IOException {
        try (var client = server.connect()) {
            client.send(request);
            String head = client.readHead();
            assertTrue(head.startsWith("HTTP/1.1 " + status + " "), head);
        }
    }
}
