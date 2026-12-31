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
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The trailers of an HTTP/2 request: the fields that frame, route or control the message are never delivered as
 * trailers (RFC 9110 §6.5.1), as over HTTP/1.1.
 */
@Timeout(60)
class Http2TrailerFieldsTest {

    private Server server;

    @BeforeEach
    void start() {
        server = Server.builder()
                .port(0)
                .handler(request -> {
                    try {
                        request.body().asInputStream().readAllBytes();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    var seen = new StringBuilder();
                    for (var trailer : request.trailers()) {
                        seen.append(trailer.name())
                                .append('=')
                                .append(trailer.value())
                                .append(';');
                    }
                    return Response.ok(seen.toString());
                })
                .build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /**
     * {@code content-length}, {@code host}, {@code te} and {@code trailer} sent as trailers are dropped, as HTTP/1.1
     * drops them since BUG-20261205-85: a handler that reads them as framing or routing fields after the body would
     * trust what the client added once the message was framed (BUG-20261209-117).
     */
    @Test
    void framingAndRoutingFieldsAreNotDeliveredAsTrailers() throws IOException {
        var reply = send(concat(
                literalWithoutIndexing("content-length", "5"),
                literalWithoutIndexing("host", "other.example"),
                literalWithoutIndexing("te", "trailers"),
                literalWithoutIndexing("trailer", "x-kept"),
                literalWithoutIndexing("x-kept", "1")));
        assertEquals(new Reply("200", "x-kept=1;"), reply);
    }

    /**
     * A connection-specific field makes any HTTP/2 message malformed, its trailers too (RFC 9113 §8.2.2): the stream
     * is reset with {@code PROTOCOL_ERROR}, and the handler never sees the field (BUG-20261209-117).
     */
    @ParameterizedTest
    @ValueSource(strings = {"connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade"})
    void aConnectionSpecificTrailerResetsTheStream(String name) throws IOException {
        assertReset(literalWithoutIndexing(name, "x"));
    }

    /**
     * A trailer of an empty name, a name that is not a lowercase token, or a value with a forbidden character is
     * malformed (RFC 9113 §8.2.1): the stream is reset with {@code PROTOCOL_ERROR}. Such trailers used to be
     * delivered to the handler (BUG-20261209-118).
     */
    @ParameterizedTest
    @MethodSource("malformedTrailers")
    void aMalformedTrailerResetsTheStream(String name, String value) throws IOException {
        assertReset(literalWithoutIndexing(name, value));
    }

    static Stream<Arguments> malformedTrailers() {
        return Stream.of(
                Arguments.of("", "v"),
                Arguments.of("X-Upper", "v"),
                Arguments.of("x name", "v"),
                Arguments.of("x-a", "a\rb"),
                Arguments.of("x-a", "a\nb"),
                Arguments.of("x-a", "a\u0000b"),
                Arguments.of("x-a", " lead"),
                Arguments.of("x-a", "trail\t"));
    }

    /** Sends a POST of {@code /} with a body and {@code trailers} on stream 1, and returns its reply. */
    private Reply send(byte[] trailers) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            write(h2, trailers);
            return h2.reply(1);
        }
    }

    /** Sends a POST with {@code trailers}, expects RST_STREAM(PROTOCOL_ERROR), then a GET on stream 3 served. */
    private void assertReset(byte[] trailers) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            write(h2, trailers);
            assertEquals(PROTOCOL_ERROR, h2.await(TYPE_RST_STREAM, 1).errorCode());
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("200", h2.reply(3).status(), "the connection goes on");
        }
    }

    private static void write(H2TestConnection h2, byte[] trailers) throws IOException {
        h2.together(() -> {
            h2.headers(1, false, requestHeaders("POST", "/"));
            h2.data(1, false, "hello".getBytes(StandardCharsets.US_ASCII));
            h2.headers(1, true, trailers);
        });
    }
}
