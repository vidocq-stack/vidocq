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
package io.vidocq.chappe.tests;

import static io.vidocq.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.chappe.api.Body;
import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.Server;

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

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void theGoawayOfAnIdleConnectionSurvivesFramesSentBeforeTheClientReadIt() throws Exception {
        int port = start(_ -> Response.ok(), Duration.ofMillis(300), Duration.ofSeconds(5));
        try (var h2 = H2TestConnection.open(port)) {
            pause(1_500); // the connection idles out, and the client has not read the GOAWAY yet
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
            pause(1_500); // 65,535 bytes sent, then the connection window stays closed past writeTimeout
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

    /** 4,000 PINGs, 68 KiB: frames of a client that has not seen the GOAWAY yet. */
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
     * Lets {@code millis} pass: the client must stay silent while the server acts on its own, and there is no state of
     * the server to wait for that a client can see without reading, which would hide the reset.
     */
    private static void pause(long millis) {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        for (long left = millis * 1_000_000L; left > 0; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }
}
