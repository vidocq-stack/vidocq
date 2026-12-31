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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Wire.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The checks of the fields of an HTTP/2 request, on the connection alone: the agreement of {@code host} and
 * {@code :authority} (BUG-20261209-116), the bytes of names and values (BUG-20261209-115, BUG-20261209-118) and the
 * filtering of trailers (BUG-20261209-117). The socket-level tests are {@code Http2RequestFieldsTest} and
 * {@code Http2TrailerFieldsTest} in {@code chappe-tests}.
 */
@Timeout(60)
class Http2RequestFieldsUnitTest {

    private static final String OK = "200";
    private static final String BAD_REQUEST = "400";
    private static final String HOST = "host";
    private static final String ECHOED = "x-v";
    private static final String GET = "GET";
    private static final String HTTP = "http";

    private final AtomicReference<Request> seen = new AtomicReference<>();

    /** Answers with the value of {@code x-v}, or {@code -}; keeps the request. */
    private Response echo(Request request) {
        seen.set(request);
        return Response.ok(request.header(ECHOED).orElse("-"));
    }

    /** Reads the whole body, keeps the request, and answers. */
    private Response readBody(Request request) {
        try {
            request.body().asInputStream().readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        seen.set(request);
        return Response.ok();
    }

    private String statusOf(byte[] block) {
        return status(exchange(this::echo, 1, headers(1, true, block)), 1);
    }

    @ParameterizedTest
    @CsvSource({
        "http, example.com, other.example",
        "http, example.com, example.com:8080",
        "https, example.com, example.com:80",
        "http, example.com:80, example.com:443"
    })
    void aHostThatDiffersFromTheAuthorityIsRefused(String scheme, String authority, String host) {
        assertEquals(BAD_REQUEST, statusOf(request(GET, scheme, authority, HOST, host)));
        assertNull(seen.get(), "the handler must not run");
    }

    @ParameterizedTest
    @CsvSource({
        "http, example.com, EXAMPLE.com",
        "http, example.com, example.com:80",
        "https, example.com:443, example.com",
        "https, example.com:, example.com",
        "ftp, example.com, example.com"
    })
    void aHostThatNamesTheAuthorityIsServed(String scheme, String authority, String host) {
        assertEquals(OK, statusOf(request(GET, scheme, authority, HOST, host)));
        assertEquals(host, seen.get().header(HOST).orElseThrow());
    }

    @Test
    void theAuthorityBecomesTheHostOfARequestWithout() {
        assertEquals(OK, statusOf(get()));
        assertEquals("localhost", seen.get().header(HOST).orElseThrow());
    }

    @Test
    void aHostWithoutAnAuthorityIsServed() {
        assertEquals(OK, statusOf(request(GET, HTTP, null, HOST, "example.com")));
        assertEquals("example.com", seen.get().header(HOST).orElseThrow());
    }

    /**
     * A request with such a field is malformed (RFC 9113 §8.2.1): a stream error PROTOCOL_ERROR (§8.1.1), its stream
     * reset without a response, the connection going on. It was answered 400 (BUG-20261211-03).
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "X-Upper", "x name", "x:colon", "x\u0000nul", "x\u007fdel", "xé"})
    void aFieldNameThatIsNotALowercaseTokenResetsTheStream(String name) {
        assertMalformed(get(name, "v"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\u0000b", "a\rb", "a\nb", "a\u0001b", " lead", "trail ", "\tlead", "trail\t"})
    void aFieldValueWithAForbiddenCharacterResetsTheStream(String value) {
        assertMalformed(get(ECHOED, value));
    }

    @Test
    void aPseudoHeaderValueWithACarriageReturnResetsTheStream() {
        assertMalformed(request(GET, HTTP, "example.com\r"));
    }

    /** Sends {@code block} on stream 1, then a valid GET on stream 3: stream 1 is reset, stream 3 served. */
    private void assertMalformed(byte[] block) {
        var frames = exchange(this::echo, 1, headers(1, true, block), headers(3, true, get()));
        Frame reset = first(frames, TYPE_RST_STREAM);
        assertNotNull(reset, "the stream is reset");
        assertEquals(1, reset.streamId());
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), reset.errorCode());
        assertNull(status(frames, 1), "no response on the malformed stream");
        assertEquals(OK, status(frames, 3), "the next stream is served");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a b\tc", "café", "x"})
    void aValidFieldValueIsServed(String value) {
        assertEquals(OK, statusOf(get(ECHOED, value)));
        assertEquals(value, seen.get().header(ECHOED).orElseThrow());
    }

    @Test
    void framingAndRoutingTrailersAreDropped() {
        var frames = sendWithTrailers(block(
                "content-length", "5", HOST, "other.example", "te", "trailers", "trailer", "x-kept", "x-kept", "1"));
        assertEquals(OK, status(frames, 1));
        var trailers = seen.get().trailers();
        assertEquals(List.of("x-kept"), names(trailers));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {"connection|close", "transfer-encoding|chunked", "upgrade|h2c", "X-Upper|v", "x name|v", "|v"})
    void aMalformedTrailerResetsTheStream(String name, String value) {
        var frames = sendWithTrailers(block(name == null ? "" : name, value));
        Frame reset = first(frames, TYPE_RST_STREAM);
        assertNotNull(reset, "the stream is reset");
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), reset.errorCode());
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @Test
    void aTrailerValueWithACarriageReturnResetsTheStream() {
        var frames = sendWithTrailers(block("x-a", "a\rb"));
        assertEquals(
                Http2ErrorCode.PROTOCOL_ERROR.code(),
                first(frames, TYPE_RST_STREAM).errorCode());
    }

    @Test
    void aPseudoHeaderInTrailersResetsTheStream() {
        // A stream error since BUG-20261210-32: it used to end the connection.
        var frames = sendWithTrailers(block(":path", "/"));
        assertEquals(
                Http2ErrorCode.PROTOCOL_ERROR.code(),
                first(frames, TYPE_RST_STREAM).errorCode());
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    /** A POST of {@code /} with a body of five bytes, then {@code trailers} on stream 1. */
    private List<Frame> sendWithTrailers(byte[] trailers) {
        return exchange(
                this::readBody,
                1,
                headers(1, false, request("POST", HTTP, "localhost")),
                frame(TYPE_DATA, 0, 1, "hello".getBytes(StandardCharsets.US_ASCII)),
                headers(1, true, trailers));
    }

    private static List<String> names(io.vidocq.transport.chappe.api.Headers headers) {
        var names = new java.util.ArrayList<String>();
        for (var entry : headers) names.add(entry.name());
        return names;
    }
}
