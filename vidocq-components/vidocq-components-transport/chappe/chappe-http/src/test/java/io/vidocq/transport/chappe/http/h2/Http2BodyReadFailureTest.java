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
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A request body that fails to read because of the client (its stream reset, by the client or for its own error, a
 * read past {@code readTimeout}, a body past {@code maxRequestSize}) is the client's failure: when that very failure
 * escapes the handler, as is or wrapped, it is no failure of the application, logged at {@code WARNING} with a stack
 * trace once per request (BUG-20261210-47).
 */
@Timeout(60)
class Http2BodyReadFailureTest {

    @Test
    void aStreamKeepsTheFirstFailureOfItsBodyRead() {
        var stream = new Http2Stream(1, 65_535, 65_535);
        InputStream body = stream.createBody().asInputStream();
        assertNull(stream.bodyReadFailure(), "no read failed yet");
        stream.cancel();

        IOException first = assertThrows(IOException.class, body::read);
        assertSame(first, stream.bodyReadFailure());
        byte[] bytes = new byte[4];
        IOException again = assertThrows(IOException.class, () -> body.read(bytes, 0, 4));
        assertSame(first, stream.bodyReadFailure(), "a later failure does not replace the first");
        assertSame(first, again, "a later read throws the first failure again");
    }

    /**
     * A handler that catches the failed read, reads again and lets that second failure escape still fails for the
     * client: the second read throws the first failure, which the connection recognises.
     */
    @Test
    void aSecondReadAfterAFailureIsStillTheClients() {
        var stream = new Http2Stream(1, 65_535, 65_535);
        stream.bodyReadFailed(new SocketTimeoutException("HTTP/2 request body read on stream 1 timed out"));
        InputStream body = stream.createBody().asInputStream();

        IOException second = assertThrows(IOException.class, body::readAllBytes);

        assertSame(stream.bodyReadFailure(), second);
        assertEquals(
                StatusCode.BAD_REQUEST,
                Http2Connection.clientBodyFailure(new UncheckedIOException(second), stream.bodyReadFailure()));
    }

    @Test
    void aBodyPastTheLimitThrowsItsFirstFailureAgain() {
        var stream = new Http2Stream(1, 65_535, 65_535);
        var tooLarge = new RequestBodyTooLargeException(10);
        stream.bodyReadFailed(tooLarge);
        InputStream body = stream.createBody().asInputStream();

        assertSame(tooLarge, assertThrows(IOException.class, body::read));
    }

    @Test
    void aReadOfAWholeBodyRecordsNoFailure() throws IOException {
        var stream = new Http2Stream(1, 65_535, 65_535);
        stream.offerData(java.nio.ByteBuffer.wrap("hi".getBytes(StandardCharsets.US_ASCII)));
        stream.signalEndStream();

        assertEquals("hi", new String(stream.createBody().asInputStream().readAllBytes(), StandardCharsets.US_ASCII));
        assertNull(stream.bodyReadFailure());
    }

    @Test
    void theBodyReadFailureOrAWrapperOfItIsTheClients() {
        var failure = new IOException("HTTP/2 stream 1 reset before the end of its request body");

        assertEquals(StatusCode.BAD_REQUEST, Http2Connection.clientBodyFailure(failure, failure));
        assertEquals(
                StatusCode.BAD_REQUEST, Http2Connection.clientBodyFailure(new UncheckedIOException(failure), failure));
        assertEquals(
                StatusCode.BAD_REQUEST,
                Http2Connection.clientBodyFailure(
                        new IllegalStateException(new UncheckedIOException(failure)), failure));
    }

    /**
     * A read interrupted (the server stops, and interrupts its handlers) is no failure of the client: {@code 503}, not
     * {@code 400}, and the thread stays interrupted (BUG-20261210-147).
     */
    @Test
    void anInterruptedReadIsNotTheClients() {
        var stream = new Http2Stream(1, 65_535, 65_535);
        InputStream body = stream.createBody().asInputStream();

        Thread.currentThread().interrupt();
        IOException failure;
        try {
            failure = assertThrows(IOException.class, body::read);
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept");
        } finally {
            assertTrue(Thread.interrupted(), "cleared for the next test");
        }

        assertInstanceOf(InterruptedIOException.class, failure);
        assertFalse(failure instanceof SocketTimeoutException, "not a timeout");
        assertSame(failure, stream.bodyReadFailure());
        assertEquals(
                StatusCode.SERVICE_UNAVAILABLE,
                Http2Connection.clientBodyFailure(new UncheckedIOException(failure), stream.bodyReadFailure()));
    }

    @Test
    void aBodyPastTheLimitIs413() {
        var tooLarge = new RequestBodyTooLargeException(10);

        assertEquals(StatusCode.PAYLOAD_TOO_LARGE, Http2Connection.clientBodyFailure(tooLarge, tooLarge));
    }

    @Test
    void anotherFailureIsTheApplications() {
        var failure = new IOException("reset");

        assertNull(Http2Connection.clientBodyFailure(new IllegalStateException("a bug"), failure));
        assertNull(Http2Connection.clientBodyFailure(new IOException("reset"), failure), "an equal one is not it");
        assertNull(Http2Connection.clientBodyFailure(new IllegalStateException("no read"), null));
    }

    @Test
    void aCauseCycleEnds() {
        var failure = new IOException("reset");
        var a = new IllegalStateException("a");
        var b = new IllegalStateException("b", a);
        a.initCause(b);

        assertNull(Http2Connection.clientBodyFailure(a, failure));
    }

    @Test
    void aStreamResetWhileTheHandlerReadsGetsNoResponse() {
        var frames = exchange(
                request -> {
                    try {
                        request.body().asInputStream().readAllBytes();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return Response.ok();
                },
                1,
                headers(1, false, request("POST", "http", "localhost", "content-length", "5")),
                frame(TYPE_DATA, FLAG_END_STREAM, 1, "abc".getBytes(StandardCharsets.US_ASCII)));

        Frame reset = first(frames, TYPE_RST_STREAM);
        assertNotNull(reset);
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), reset.errorCode());
        assertNull(status(frames, 1));
        assertNull(first(frames, TYPE_GOAWAY));
    }
}
