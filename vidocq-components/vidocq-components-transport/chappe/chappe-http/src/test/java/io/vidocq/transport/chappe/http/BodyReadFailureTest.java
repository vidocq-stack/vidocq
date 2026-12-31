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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.Test;

/**
 * A body stream keeps the first {@link IOException} a read threw, so that the connection tells the client's cut body
 * from a failure of the application (BUG-20261209-120), and a read the server interrupted from both
 * (BUG-20261211-61).
 */
class BodyReadFailureTest {

    @Test
    void aBodyCutShortKeepsItsFirstReadFailure() {
        RequestBodyInputStream body = HttpBodyReader.fixedLength(
                ByteBuffer.wrap("he".getBytes(StandardCharsets.US_ASCII)), new SlicedChannel("llo", 2), 10);
        assertNull(body.readFailure(), "no read failed yet");

        IOException first = assertThrows(IOException.class, body::readAllBytes);
        assertSame(first, body.readFailure());
        assertTrue(body.failed());

        IOException again = assertThrows(IOException.class, body::read);
        assertSame(first, body.readFailure(), "a later failure does not replace the first");
        assertEquals(first.getClass(), again.getClass());
    }

    /**
     * {@code Server.stop()} interrupts the handlers. Over HTTP/1.1 the interrupt closes the channel a body read waits
     * on, a {@link ClosedByInterruptException}: no failure of the client, answered {@code 503} as over HTTP/2
     * (BUG-20261210-147), not {@code 400}. A read past its deadline and a body cut short stay the client's.
     */
    @Test
    void aReadInterruptedByTheServerIsNotTheClients() throws IOException {
        var pipe = Pipe.open();
        IOException failure;
        try {
            RequestBodyInputStream body =
                    HttpBodyReader.fixedLength(ByteBuffer.allocate(16).flip(), pipe.source(), 10);
            Thread.currentThread().interrupt();
            assertThrows(ClosedByInterruptException.class, body::read);
            failure = body.readFailure();
        } finally {
            boolean wasInterrupted = Thread.interrupted();
            pipe.sink().close();
            assertTrue(wasInterrupted, "the interrupt is kept");
        }
        assertEquals(StatusCode.SERVICE_UNAVAILABLE, HttpConnection.bodyReadFailureStatus(failure));
        assertEquals(
                StatusCode.SERVICE_UNAVAILABLE,
                HttpConnection.bodyReadFailureStatus(new InterruptedIOException("interrupted")));
        assertEquals(
                StatusCode.BAD_REQUEST, HttpConnection.bodyReadFailureStatus(new SocketTimeoutException("deadline")));
        assertEquals(StatusCode.BAD_REQUEST, HttpConnection.bodyReadFailureStatus(new EOFException("cut short")));
    }

    @Test
    void aWholeBodyHasNoReadFailure() throws IOException {
        RequestBodyInputStream body = HttpBodyReader.fixedLength(
                ByteBuffer.wrap("he".getBytes(StandardCharsets.US_ASCII)), new SlicedChannel("llo", 2), 5);

        assertEquals("hello", new String(body.readAllBytes(), StandardCharsets.US_ASCII));
        assertNull(body.readFailure());
    }
}
