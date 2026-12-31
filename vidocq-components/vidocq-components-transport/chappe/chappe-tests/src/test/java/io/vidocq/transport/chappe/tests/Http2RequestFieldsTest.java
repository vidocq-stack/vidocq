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
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The fields of an HTTP/2 request that RFC 9113 §8.2.1 makes malformed reset their stream alone,
 * {@code RST_STREAM(PROTOCOL_ERROR)} (§8.1.1, BUG-20261211-03); a {@code host} that contradicts {@code :authority}
 * (§8.3.1) is answered {@code 400}. Either way before the handler runs; the connection and its other streams go on.
 */
@Timeout(60)
class Http2RequestFieldsTest {

    private Server server;
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void start() {
        server = Server.builder()
                .port(0)
                .handler(request -> {
                    calls.incrementAndGet();
                    return Response.ok(request.header("x-v")
                            .or(() -> request.header("host"))
                            .orElse("-"));
                })
                .build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /**
     * A field of an empty name, which HPACK can carry, is malformed (RFC 9113 §8.2.1). It used to fail the frame loop
     * with a {@code StringIndexOutOfBoundsException}: a {@code WARNING} with its stack trace and
     * {@code GOAWAY(INTERNAL_ERROR)}, every stream of the connection lost (BUG-20261209-115).
     */
    @Test
    void aFieldOfAnEmptyNameIsRefusedOnItsStreamAlone() throws IOException {
        assertResetThenServed(requestHeaders("GET", "/", "", "value"));
    }

    /**
     * A field name that is not a lowercase token is malformed (RFC 9113 §8.2.1 and §8.2, RFC 9110 §5.1): an uppercase
     * letter, a space, a colon, a control, a byte above 0x7E or a delimiter. It used to reach the handler
     * (BUG-20261209-118).
     */
    @ParameterizedTest
    @ValueSource(strings = {"X-Upper", "x name", "x:colon", "x\u0000nul", "x\u007fdel", "xé", "x\tname", "x\"q"})
    void aFieldNameThatIsNotALowercaseTokenIsRefused(String name) throws IOException {
        assertResetThenServed(requestHeaders("GET", "/", name, "value"));
    }

    /**
     * A field value holding NUL, CR, LF or another control but HTAB, or that starts or ends with SP or HTAB, is
     * malformed (RFC 9113 §8.2.1, RFC 9110 §5.5). It used to reach the handler, which could copy a CR LF into a
     * response or a log line (BUG-20261209-118).
     */
    @ParameterizedTest
    @ValueSource(strings = {"a\u0000b", "a\rb", "a\nb", "a\u0001b", "a\u007fb", " lead", "trail ", "\tlead", "trail\t"})
    void aFieldValueWithAForbiddenCharacterIsRefused(String value) throws IOException {
        assertResetThenServed(requestHeaders("GET", "/", "x-v", value));
    }

    /** The same rule holds for a pseudo-header value: a CR in {@code :authority} is malformed (BUG-20261209-118). */
    @Test
    void aPseudoHeaderValueWithACarriageReturnIsRefused() throws IOException {
        assertResetThenServed(request("http", "example.com\r"));
    }

    /** Inner SP and HTAB, obs-text and an empty value are field values, served. */
    @ParameterizedTest
    @ValueSource(strings = {"a b\tc", "café", ""})
    void aValidFieldValueIsServed(String value) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, requestHeaders("GET", "/", "x-v", value));
            h2.flush();
            var reply = h2.reply(1);
            assertEquals("200", reply.status());
            // The reply body is read as ASCII: the obs-text value is only checked as served.
            if (value.chars().allMatch(c -> c < 0x80)) assertEquals(value, reply.body(), "the value is delivered");
        }
    }

    /**
     * A {@code host} field that names another authority than {@code :authority} is malformed (RFC 9113 §8.3.1). It
     * used to be served, the handler reading a {@code Host} the request's {@code :authority} contradicts
     * (BUG-20261209-116).
     */
    @ParameterizedTest
    @CsvSource({
        "http, example.com, other.example",
        "http, example.com, example.com:8080",
        "http, example.com:8080, example.com",
        "https, example.com, example.com:80",
        "http, example.com:80, example.com:443"
    })
    void aHostThatDiffersFromTheAuthorityIsRefused(String scheme, String authority, String host) throws IOException {
        assertRefusedThenServed(request(scheme, authority, "host", host));
    }

    /** The same authority, spelt in another case or with the default port of the scheme, is served. */
    @ParameterizedTest
    @CsvSource({
        "http, example.com, example.com",
        "http, example.com, EXAMPLE.com",
        "http, example.com, example.com:80",
        "http, example.com:80, example.com",
        "https, example.com:443, example.com",
        "https, [::1], [::1]:443"
    })
    void aHostThatNamesTheAuthorityIsServed(String scheme, String authority, String host) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, request(scheme, authority, "host", host));
            h2.flush();
            assertEquals(new Reply("200", host), h2.reply(1));
        }
    }

    /** A GET of {@code /} with this {@code :scheme} and {@code :authority}, then {@code extra} name/value pairs. */
    private static byte[] request(String scheme, String authority, String... extra) {
        var block = concat(
                literalWithoutIndexing(":method", "GET"),
                literalWithoutIndexing(":scheme", scheme),
                literalWithoutIndexing(":authority", authority),
                literalWithoutIndexing(":path", "/"));
        for (int i = 0; i < extra.length; i += 2) {
            block = concat(block, literalWithoutIndexing(extra[i], extra[i + 1]));
        }
        return block;
    }

    /** Sends {@code block} on stream 1, expects {@code 400}, then a valid GET on stream 3 served. */
    private void assertRefusedThenServed(byte[] block) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block);
            h2.flush();
            assertEquals("400", h2.reply(1).status());
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("200", h2.reply(3).status());
        }
        assertEquals(1, calls.get(), "only the valid request reaches the handler");
    }

    /**
     * Sends {@code block} on stream 1, expects {@code RST_STREAM(PROTOCOL_ERROR)} and no response, then a valid GET on
     * stream 3 served: a malformed request is a stream error (RFC 9113 §8.1.1), it was answered 400
     * (BUG-20261211-03).
     */
    private void assertResetThenServed(byte[] block) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block);
            h2.flush();
            var first = h2.await(H2TestConnection.TYPE_RST_STREAM, 1);
            assertEquals(H2TestConnection.PROTOCOL_ERROR, first.errorCode());
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("200", h2.reply(3).status());
        }
        assertEquals(1, calls.get(), "only the valid request reaches the handler");
    }
}
