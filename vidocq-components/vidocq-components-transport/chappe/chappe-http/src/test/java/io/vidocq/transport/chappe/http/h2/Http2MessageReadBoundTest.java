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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The reads of the body of a gRPC message whose prefix arrived may wait a bound in all while the message brings fewer
 * than 1 KiB; a read that times out ends the call as an idle one does, a plain request body's read does not
 * (BUG-20270101-103).
 */
@Timeout(30)
class Http2MessageReadBoundTest {

    private static final int WINDOW = 65_535;

    private final Http2Stream stream = new Http2Stream(1, WINDOW, WINDOW);

    @Test
    void aMessageReadThatTimesOutEndsTheCallAsAnIdleOneDoes() {
        stream.boundMessageRead(Duration.ofMillis(200));
        assertTrue(stream.isMessageReadBound());

        var failure = assertThrows(
                SocketTimeoutException.class,
                () -> stream.createBody().asInputStream().read());

        assertTrue(stream.idleTimedOut(), "the call ends UNAVAILABLE");
        assertTrue(stream.endedByIdleTimeout(failure));
    }

    @Test
    void aBodyReadThatTimesOutOutsideAMessageIsNotAnIdleTimeout() {
        stream.bodyReadTimeout(Duration.ofMillis(200));
        assertFalse(stream.isMessageReadBound());

        var failure = assertThrows(
                SocketTimeoutException.class,
                () -> stream.createBody().asInputStream().read());

        assertFalse(stream.idleTimedOut(), "a plain body read that timed out is a failure of the request");
        assertFalse(stream.endedByIdleTimeout(failure));
    }

    @Test
    void liftingTheBoundEndsItsEffect() throws Exception {
        stream.boundMessageRead(Duration.ofMillis(200));
        stream.boundMessageRead(null);
        assertFalse(stream.isMessageReadBound());
        assertEquals(null, stream.bodyReadTimeout());
        var late = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(400); // NOSONAR java:S2925 - longer than the bound there was
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            stream.offerData(ByteBuffer.wrap(new byte[] {9}));
        });

        assertEquals(9, stream.createBody().asInputStream().read());

        late.join();
    }
}
