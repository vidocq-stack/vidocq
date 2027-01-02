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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The request body bytes a stream queues and nobody reads are charged to the request body budget, given back as they
 * are read, or when the stream drops the body, once.
 */
@Timeout(30)
class Http2StreamRequestBodyBudgetTest {

    private static final int WINDOW = 65_535;
    private static final Object PEER = "203.0.113.0";

    private final AtomicInteger credited = new AtomicInteger();
    private final Http2RequestBodyBudget budget = new Http2RequestBodyBudget(10_000);
    private final Http2Stream stream = new Http2Stream(1, WINDOW, WINDOW);

    Http2StreamRequestBodyBudgetTest() {
        stream.connectionCredit(credited::addAndGet);
        stream.bodyBudget(budget, PEER);
    }

    private static ByteBuffer bytes(int n) {
        return ByteBuffer.wrap(new byte[n]);
    }

    @Test
    void queuedBytesAreChargedUntilTheyAreRead() throws IOException {
        assertEquals(1_000, stream.offerData(bytes(1_000)));
        assertEquals(1_000, budget.held());
        assertEquals(1_000, budget.held(PEER));

        InputStream in = stream.createBody().asInputStream();
        in.readNBytes(400);

        assertEquals(600, budget.held(), "what the reader consumed is charged no more");
    }

    @Test
    void aFrameThatDoesNotFitIsNotQueued() {
        assertEquals(2_500, stream.offerData(bytes(2_500)));

        assertEquals(Http2Stream.OVER_BUDGET, stream.offerData(bytes(1)), "the share of the address is 2,500");
        assertEquals(2_500, budget.held(), "nothing more was charged");
        assertEquals(0, credited.get(), "and nothing was credited: the caller resets the stream");
    }

    @Test
    void droppingTheBodyGivesBackTheBudgetAndTheConnectionWindowOnce() {
        stream.offerData(bytes(1_000));
        stream.offerData(bytes(500));

        stream.dropRequestBody();
        stream.dropRequestBody();
        stream.close();

        assertEquals(0, budget.held());
        assertEquals(1_500, credited.get(), "the connection window got its room back, once");
    }

    @Test
    void theDataThatComesAfterTheDropIsDroppedAndChargesNothing() {
        stream.dropRequestBody();

        assertEquals(0, stream.offerData(bytes(1_000)));
        assertEquals(0, budget.held());
        assertEquals(true, stream.isBodyDropped());
    }

    @Test
    void aReaderAfterTheDropFailsInsteadOfReadingACutBody() {
        stream.offerData(bytes(100));
        stream.signalEndStream();
        stream.dropRequestBody();

        InputStream in = stream.createBody().asInputStream();

        assertThrows(IOException.class, in::read);
    }

    @Test
    void closingTheStreamGivesBackWhatIsUnread() {
        stream.offerData(bytes(700));

        stream.close();

        assertEquals(0, budget.held());
        assertEquals(700, credited.get());
    }

    @Test
    void aStreamWithoutABudgetChargesNothing() {
        var free = new Http2Stream(3, WINDOW, WINDOW);
        free.connectionCredit(_ -> {});

        assertEquals(50_000, free.offerData(bytes(50_000)));
        assertEquals(0, budget.held());
    }
}
