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

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@code GOAWAY} the server sends at a deadline ({@code idleTimeout}, {@code readTimeout}) or on a connection
 * window its peer keeps closed must reach the client, as the {@code GOAWAY} of a connection error does
 * (BUG-20261211-05). The server closed at once after writing it: frames the client sent before it read the
 * {@code GOAWAY} reached a closed socket, the TCP stack answered with a reset, and the reset destroyed what the client
 * had not read yet, the {@code GOAWAY} with it (BUG-20261211-13). The server now drains what the client still sends
 * for a bounded time before it closes.
 */
@Timeout(60)
class Http2DeadlineGoawayLingerTest {

    private static final int NO_ERROR = 0x0;
    private static final int TYPE_PING = 0x6;
    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;

    /** How long the client waits once the GOAWAY is there, before it sends: a tenth of the 2 s a server lingers. */
    private static final Duration SETTLE = Duration.ofMillis(200);

    /** How long the frames before the GOAWAY may take to arrive: tens of times the deadlines of the test. */
    private static final Duration ARRIVAL = Duration.ofSeconds(15);

    /** A GOAWAY without debug data: a frame header and 8 bytes. */
    private static final int GOAWAY_BYTES = 9 + 8;

    /** The least a HEADERS frame of a {@code :status} takes: a frame header and one byte of an indexed field. */
    private static final int HEADERS_BYTES = 9 + 1;

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void theGoawayOfAnIdleConnectionSurvivesFramesSentBeforeTheClientReadIt() throws Exception {
        int port = start(_ -> Response.ok(), Duration.ofMillis(300), Duration.ofSeconds(5));
        try (var h2 = H2TestConnection.open(port)) {
            // The connection idles out: its GOAWAY, the only frame after the SETTINGS exchange, is there, unread.
            awaitUnread(h2, GOAWAY_BYTES);
            sendPings(h2);

            assertEquals(NO_ERROR, goawayThenEnd(h2), "the client reads the GOAWAY, then the end of stream");
        }
    }

    @Test
    void theGoawayOfAConnectionWindowKeptClosedSurvivesFramesSentBeforeTheClientReadIt() throws Exception {
        int port = start(_ -> Response.ok(Body.of(new byte[200_000])), Duration.ofSeconds(30), Duration.ofMillis(300));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 30))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            // 65,535 bytes of DATA after the HEADERS, then the connection window stays closed past writeTimeout: the
            // GOAWAY follows them, unread. The least those take: DATA frames of 16,384 bytes at most, the client's
            // MAX_FRAME_SIZE, so 4 frame headers at least, whatever the layout the server picks.
            awaitUnread(h2, HEADERS_BYTES + 65_535 + 4 * 9 + GOAWAY_BYTES);
            sendPings(h2);

            assertEquals(ENHANCE_YOUR_CALM, goawayThenEnd(h2), "the client reads the GOAWAY, then the end of stream");
        }
    }

    private int start(Handler handler, Duration idleTimeout, Duration writeTimeout) {
        server = Server.builder()
                .port(0)
                .idleTimeout(idleTimeout)
                .readTimeout(Duration.ofSeconds(30))
                .writeTimeout(writeTimeout)
                .handler(handler)
                .build();
        server.start();
        return server.port();
    }

    /**
     * 4,000 PINGs, 68 KiB: frames of a client that has not seen the GOAWAY yet. Sent once the GOAWAY is there, so the
     * server, which reads nothing after its GOAWAY, never ends the connection for them with a GOAWAY of another code.
     */
    private static void sendPings(H2TestConnection h2) throws IOException {
        var pings = new ByteArrayOutputStream();
        for (int i = 0; i < 4_000; i++) {
            pings.writeBytes(new byte[] {0, 0, 8, TYPE_PING, 0, 0, 0, 0, 0});
            pings.writeBytes(new byte[8]);
        }
        h2.rawBytes(pings.toByteArray());
        h2.flush();
    }

    /** Reads frames up to the end of stream: the error code of the GOAWAY among them, -1 when none. */
    private static int goawayThenEnd(H2TestConnection h2) throws IOException {
        int goaway = -1;
        boolean ended = false;
        while (!ended) {
            try {
                var frame = h2.read();
                if (frame.type() == TYPE_GOAWAY && goaway < 0) goaway = frame.goawayErrorCode();
            } catch (EOFException _) {
                ended = true;
            }
        }
        return goaway;
    }

    /**
     * Waits until at least {@code bytes} the server sent wait unread: the client must not read them, or the reset
     * would find nothing to destroy, and must not send before them, or the server reads its frames before its
     * deadline. Fails with the bytes there after {@link #ARRIVAL}, far past the deadlines of the test, rather than
     * hang to the timeout of the class. Then {@link #SETTLE} more, for a server that closes at once to have closed:
     * well within the 2 s a lingering server waits for the client's next frame, so that a stalled machine may make the
     * test miss a server that closes at once, never fail one that lingers.
     */
    private static void awaitUnread(H2TestConnection h2, int bytes) throws IOException {
        long deadline = System.nanoTime() + ARRIVAL.toNanos();
        int unread;
        while ((unread = h2.available()) < bytes) {
            if (System.nanoTime() - deadline > 0) {
                fail("the server sent " + unread + " bytes in " + ARRIVAL + ", " + bytes
                        + " expected at least before its GOAWAY: the frames it sends changed");
            }
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
        LockSupport.parkNanos(SETTLE.toNanos());
    }
}
