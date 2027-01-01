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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The request body bytes a stream queues hold room of the connection receive window until the application reads them,
 * or the stream ends, and then give it back, once: the window is credited as the body is consumed, not as DATA
 * arrives, so a connection buffers no more unread bodies than its window, whatever its number of streams.
 */
@Timeout(30)
class Http2StreamConnectionCreditTest {

    private static final int WINDOW = 65_535;

    private final AtomicInteger credited = new AtomicInteger();
    private final Http2Stream stream = new Http2Stream(1, WINDOW, WINDOW);

    Http2StreamConnectionCreditTest() {
        stream.connectionCredit(credited::addAndGet);
    }

    private static ByteBuffer bytes(int n) {
        return ByteBuffer.wrap(new byte[n]);
    }

    /** DATA queued and not read gives nothing back: the connection window stays held. */
    @Test
    void bytesNobodyReadsHoldTheConnectionWindow() {
        assertEquals(1_000, stream.offerData(bytes(1_000)));
        assertEquals(500, stream.offerData(bytes(500)));

        assertEquals(0, credited.get());
    }

    /** What the reader consumes, and only that, goes back to the connection window. */
    @Test
    void whatTheReaderConsumesGoesBack() throws IOException {
        stream.offerData(bytes(1_000));
        stream.offerData(bytes(500));
        stream.signalEndStream();

        InputStream in = stream.createBody().asInputStream();
        assertEquals(0, in.read(), "the first byte");
        assertEquals(1, credited.get());
        assertEquals(600, in.read(new byte[600]));
        assertEquals(601, credited.get(), "one byte, then 600 of the first buffer");
        in.readAllBytes();
        assertEquals(1_500, credited.get(), "the whole body, once read");
    }

    /** A stream that ends with its body unread gives the rest back, once, and the reader's late reads give nothing. */
    @Test
    void aStreamThatEndsUnreadGivesTheRestBackOnce() throws IOException {
        stream.offerData(bytes(1_000));
        stream.offerData(bytes(500));
        InputStream in = stream.createBody().asInputStream();
        assertEquals(10, in.read(new byte[10]));
        assertEquals(10, credited.get());

        stream.close();
        assertEquals(1_500, credited.get(), "the 10 read, then the 1,490 left");
        stream.close();
        stream.cancel();
        assertEquals(1_500, credited.get(), "released once");

        assertEquals(990, in.read(new byte[2_000]), "the buffer the reader holds is still readable");
        assertEquals(1_500, credited.get(), "and gives nothing back a second time");
    }

    /** A body rejected for its size is dropped: its bytes go back at once. */
    @Test
    void aRejectedBodyGivesItsBytesBack() {
        stream.bodyLimit(1);
        stream.offerData(bytes(100));
        assertTrue(stream.exceedsBodyLimit(2));
        assertFalse(stream.passBodyLimit());

        assertTrue(stream.rejectBody());

        assertEquals(100, credited.get());
        assertEquals(0, stream.offerData(bytes(10)), "a frame dropped after the rejection holds no room");
    }

    /** A cancelled stream queues nothing more, the body it received is cut: its reader fails, whatever arrives. */
    @Test
    void bytesQueuedAfterACancelAreDroppedAndHoldNoRoom() {
        stream.cancel();

        assertEquals(0, stream.offerData(bytes(10)), "the caller gives these back at once");
        stream.signalEndStream();
        assertThrows(
                IOException.class, () -> stream.createBody().asInputStream().readAllBytes());
        assertEquals(0, credited.get(), "and the reader gives nothing back for them");
    }

    /** The bytes a stream queued and nobody read are dropped when it is cancelled, not kept for a handler that runs on. */
    @Test
    void aCancelDropsTheBodyQueuedAndUnread() {
        stream.offerData(bytes(1_000));
        stream.offerData(bytes(500));
        var in = stream.createBody().asInputStream();

        stream.cancel();

        assertEquals(1_500, credited.get(), "their room goes back to the connection window");
        assertThrows(IOException.class, in::read);
        assertEquals(1_500, credited.get(), "once");
    }

    /** A body that ended and was cancelled before it was read is not a whole body: no clean end of file. */
    @Test
    void aBodyThatEndedAndWasCancelledUnreadIsNotReadAsWhole() {
        stream.offerData(bytes(1_000));
        stream.signalEndStream();
        stream.cancel();

        assertThrows(
                IOException.class, () -> stream.createBody().asInputStream().readAllBytes());
    }

    /** A cancel drops what was queued, not what the reader already took. */
    @Test
    void aCancelKeepsWhatTheReaderAlreadyHolds() throws IOException {
        stream.offerData(bytes(1_000));
        stream.offerData(bytes(500));
        InputStream in = stream.createBody().asInputStream();
        assertEquals(10, in.read(new byte[10]));

        stream.cancel();

        assertEquals(990, in.read(new byte[2_000]));
        assertThrows(IOException.class, in::read);
    }
}
