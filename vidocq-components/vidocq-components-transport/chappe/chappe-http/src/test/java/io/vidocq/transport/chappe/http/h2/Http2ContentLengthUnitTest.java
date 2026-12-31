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
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The {@code content-length} of an HTTP/2 request is one decimal value, and the DATA frames of the request add up to
 * it; otherwise the request is malformed, a stream error PROTOCOL_ERROR (RFC 9113 §8.1.1): its stream is reset before
 * the handler reads a body of another length, and the connection goes on (BUG-20261210-34).
 */
@Timeout(60)
class Http2ContentLengthUnitTest {

    private static final String CONTENT_LENGTH = "content-length";
    private static final String OK = "200";
    private static final String HELLO = "hello";

    private final AtomicReference<String> body = new AtomicReference<>();

    /** Reads the whole body and answers 200; a failed read throws, so the stream gets no response. */
    private Response readBody(Request request) {
        try {
            body.set(new String(request.body().asInputStream().readAllBytes(), StandardCharsets.US_ASCII));
        } catch (IOException e) {
            throw new IllegalStateException("the body read failed", e);
        }
        return Response.ok();
    }

    private static byte[] post(String... extra) {
        return request("POST", "http", "localhost", extra);
    }

    private static byte[] data(boolean endStream, String bytes) {
        return frame(TYPE_DATA, endStream ? FLAG_END_STREAM : 0, 1, bytes.getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void aBodyOfTheDeclaredLengthIsServed() {
        var frames = exchange(this::readBody, 1, headers(1, false, post(CONTENT_LENGTH, "5")), data(true, HELLO));

        assertEquals(OK, status(frames, 1));
        assertEquals(HELLO, body.get());
    }

    @Test
    void aBodyInSeveralFramesOfTheDeclaredLengthIsServed() {
        var frames = exchange(
                this::readBody,
                1,
                headers(1, false, post(CONTENT_LENGTH, "5", CONTENT_LENGTH, "5")),
                data(false, "hel"),
                data(true, "lo"));

        assertEquals(OK, status(frames, 1));
        assertEquals(HELLO, body.get());
    }

    @Test
    void aShorterBodyResetsTheStream() {
        var frames = exchange(this::readBody, 1, headers(1, false, post(CONTENT_LENGTH, "5")), data(true, "abc"));

        assertMalformed(frames);
        assertNull(body.get(), "the handler never reads a complete body");
    }

    @Test
    void aLongerBodyResetsTheStreamOnItsFirstExtraByte() {
        var frames = exchange(
                this::readBody,
                1,
                headers(1, false, post(CONTENT_LENGTH, "3")),
                data(false, "ab"),
                data(false, "cd"),
                data(true, "ef"));

        assertMalformed(frames);
        assertNull(body.get());
    }

    @Test
    void aDeclaredLengthWithoutDataResetsTheStream() {
        var frames = exchange(this::readBody, 0, headers(1, true, post(CONTENT_LENGTH, "5")));

        assertMalformed(frames);
    }

    @Test
    void aZeroLengthWithoutDataIsServed() {
        var frames = exchange(this::readBody, 1, headers(1, true, post(CONTENT_LENGTH, "0")));

        assertEquals(OK, status(frames, 1));
        assertEquals("", body.get());
    }

    @Test
    void trailersEndTheBodyAtTheDeclaredLength() {
        var frames = exchange(
                this::readBody,
                1,
                headers(1, false, post(CONTENT_LENGTH, "5")),
                data(false, HELLO),
                headers(1, true, block("x-checksum", "1")));

        assertEquals(OK, status(frames, 1));
    }

    @Test
    void trailersThatEndAShorterBodyResetTheStream() {
        var frames = exchange(
                this::readBody,
                1,
                headers(1, false, post(CONTENT_LENGTH, "6")),
                data(false, HELLO),
                headers(1, true, block("x-checksum", "1")));

        assertMalformed(frames);
    }

    @ParameterizedTest
    @ValueSource(strings = {"5, 5", "5,5", "abc", "", "-1", "+5", "0x5", "1e3", "99999999999999999999"})
    void aValueThatIsNotOneDecimalNumberResetsTheStream(String value) {
        var frames = exchange(this::readBody, 0, headers(1, false, post(CONTENT_LENGTH, value)), data(true, HELLO));

        assertMalformed(frames);
    }

    @Test
    void twoDifferentValuesResetTheStream() {
        var frames = exchange(
                this::readBody,
                0,
                headers(1, false, post(CONTENT_LENGTH, "5", CONTENT_LENGTH, "6")),
                data(true, HELLO));

        assertMalformed(frames);
    }

    @Test
    void theNextStreamIsServed() {
        var frames = exchange(
                this::readBody,
                1,
                headers(1, false, post(CONTENT_LENGTH, "x")),
                headers(3, true, post(CONTENT_LENGTH, "0")));

        assertEquals(OK, status(frames, 3));
    }

    private static void assertMalformed(List<Frame> frames) {
        Frame reset = null;
        for (Frame f : frames) {
            if (f.type() == TYPE_RST_STREAM && f.streamId() == 1) {
                reset = f;
                break;
            }
        }
        assertNotNull(reset, "stream 1 is reset");
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), reset.errorCode());
        assertNull(status(frames, 1), "no response on the malformed stream");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }
}
