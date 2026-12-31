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

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A request head that RFC 9113 makes malformed (§8.1.1: §8.2.2, §8.3) is a stream error PROTOCOL_ERROR: its stream
 * is reset, its handler never runs, and the other streams of the connection go on (BUG-20261210-32).
 */
@Timeout(60)
class Http2MalformedRequestUnitTest {

    private static final String METHOD = ":method";
    private static final String SCHEME = ":scheme";
    private static final String AUTHORITY = ":authority";
    private static final String PATH = ":path";
    private static final String GET = "GET";
    private static final String HTTP = "http";
    private static final String LOCALHOST = "localhost";
    private static final String ROOT = "/";

    private final AtomicInteger served = new AtomicInteger();

    private Response count(Request request) {
        served.incrementAndGet();
        return Response.ok();
    }

    static Stream<Arguments> malformedHeads() {
        return Stream.of(
                Arguments.of("te other than trailers", get("te", "gzip")),
                Arguments.of("te of two values", get("te", "trailers, deflate")),
                Arguments.of("connection-specific field", get("connection", "close")),
                Arguments.of("transfer-encoding", get("transfer-encoding", "chunked")),
                Arguments.of("duplicate :path", get(PATH, "/again")),
                Arguments.of("duplicate :method", block(METHOD, GET, METHOD, GET, SCHEME, HTTP, PATH, ROOT)),
                Arguments.of("empty :path", block(METHOD, GET, SCHEME, HTTP, AUTHORITY, LOCALHOST, PATH, "")),
                Arguments.of("no :method", block(SCHEME, HTTP, AUTHORITY, LOCALHOST, PATH, ROOT)),
                Arguments.of("no :path", block(METHOD, GET, SCHEME, HTTP, AUTHORITY, LOCALHOST)),
                Arguments.of("unknown pseudo-header", get(":protocol", "websocket")),
                Arguments.of("response pseudo-header", block(":status", "200", METHOD, GET, SCHEME, HTTP, PATH, ROOT)),
                Arguments.of(
                        "pseudo-header after a regular field",
                        block(METHOD, GET, SCHEME, HTTP, "x-a", "1", PATH, ROOT)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedHeads")
    void aMalformedRequestResetsItsStreamAlone(String name, byte[] head) {
        var frames = exchange(this::count, 1, headers(1, true, head), headers(3, true, get()));

        assertResetWithProtocolError(frames, 1);
        assertEquals("200", status(frames, 3), "the next stream is served");
        assertEquals(1, served.get(), "only the well-formed request reaches the handler");
    }

    @Test
    void aMalformedRequestWithABodyIgnoresTheDataThatFollows() {
        var frames = exchange(
                this::count,
                1,
                headers(1, false, get("te", "gzip")),
                frame(TYPE_DATA, FLAG_END_STREAM, 1, new byte[] {1, 2, 3}),
                headers(3, true, get()));

        assertResetWithProtocolError(frames, 1);
        assertEquals("200", status(frames, 3));
    }

    @Test
    void teTrailersIsMatchedWithoutRegardToCase() {
        var frames = exchange(this::count, 1, headers(1, true, get("te", "Trailers")));

        assertEquals("200", status(frames, 1));
        assertNull(first(frames, TYPE_RST_STREAM));
    }

    @Test
    void aPseudoHeaderInTrailersResetsItsStreamAlone() {
        // The handler waits for the end of the body, so the trailers arrive while the stream is open.
        var frames = exchange(
                request -> {
                    try {
                        request.body().asInputStream().readAllBytes();
                    } catch (java.io.IOException _) {
                        return Response.ok("reset");
                    }
                    return Response.ok();
                },
                1,
                headers(1, false, get()),
                frame(TYPE_DATA, 0, 1, new byte[] {1}),
                headers(1, true, block(PATH, ROOT)));

        assertResetWithProtocolError(frames, 1);
    }

    private static void assertResetWithProtocolError(List<Frame> frames, int streamId) {
        Frame reset = null;
        for (Frame f : frames) {
            if (f.type() == TYPE_RST_STREAM && f.streamId() == streamId) {
                reset = f;
                break;
            }
        }
        assertNotNull(reset, "stream " + streamId + " is reset");
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), reset.errorCode());
        assertNull(status(frames, streamId), "no response on the malformed stream");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }
}
