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
package io.vidocq.transport.chappe.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.ConnectionShares;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A server at {@code maxConnections} closes the HTTP/1.1 connection that has waited longest for its next request
 * instead of accepting no one until a connection ends (BUG-20270102-05).
 */
@Timeout(60)
class IdleEvictionTest {

    private static final byte[] GET =
            "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private final List<Socket> sockets = new ArrayList<>();
    private Server server;

    @AfterEach
    void tearDown() throws IOException {
        for (Socket socket : sockets) socket.close();
        if (server != null) server.stop();
    }

    private void start(int max, boolean evictIdle) {
        server = new ChappeServerBuilder()
                .port(0)
                .maxConnections(max)
                .connectionShares(new ConnectionShares(-1, -1, 100, 10, evictIdle))
                .handler(_ -> Response.ok("served"))
                .build();
        server.start();
    }

    private Socket connect() throws IOException {
        var socket = new Socket(InetAddress.getLoopbackAddress(), server.port());
        socket.setSoTimeout(10_000);
        sockets.add(socket);
        return socket;
    }

    private static String statusLine(Socket socket) throws IOException {
        var line = new StringBuilder();
        int b;
        while ((b = socket.getInputStream().read()) != -1 && b != '\n') line.append((char) b);
        return line.toString().strip();
    }

    private static void request(Socket socket) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(GET);
        out.flush();
    }

    private void awaitConnections(int expected) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (((ChappeServer) server).connectionsInUse() != expected && System.nanoTime() < deadline) {
            LockSupport.parkNanos(10_000_000L);
        }
        assertEquals(expected, ((ChappeServer) server).connectionsInUse());
    }

    @Test
    void theConnectionThatWaitedLongestIsClosedWhenTheServerIsFull() throws Exception {
        start(2, true);
        Socket oldest = connect();
        request(oldest);
        assertTrue(statusLine(oldest).startsWith("HTTP/1.1 200"));
        awaitConnections(1);
        Socket newer = connect();
        request(newer);
        assertTrue(statusLine(newer).startsWith("HTTP/1.1 200"));

        // the server is full: the connection idle for longest is closed, so that a third one is served at once
        Socket third = connect();
        request(third);

        assertTrue(statusLine(third).startsWith("HTTP/1.1 200"), "accepted once the oldest idle connection was closed");
        assertTrue(closedByTheServer(oldest), "the connection idle for longest was closed");
    }

    private static boolean closedByTheServer(Socket socket) throws IOException {
        socket.setSoTimeout(10_000);
        try {
            // what is left of the response it sent, then the end of the stream
            while (socket.getInputStream().read() != -1) {
                // drained
            }
            return true;
        } catch (java.net.SocketException _) {
            return true; // reset
        }
    }

    @Test
    void aServerThatDoesNotEvictLeavesTheNewConnectionWaiting() throws Exception {
        start(1, false);
        Socket idle = connect();
        request(idle);
        assertTrue(statusLine(idle).startsWith("HTTP/1.1 200"));
        awaitConnections(1);
        Socket waiting = connect();
        request(waiting);
        waiting.setSoTimeout(500);

        assertFalse(idleWasClosed(idle), "the idle connection is kept");
        assertEquals(1, ((ChappeServer) server).connectionsInUse());
    }

    @Test
    void aConnectionThatSentNoRequestYetIsNotClosedForIt() throws Exception {
        start(1, true);
        Socket silent = connect();
        awaitConnections(1);
        Socket other = connect();
        request(other);
        other.setSoTimeout(500);

        assertThrows(java.net.SocketTimeoutException.class, () -> statusLine(other));
        assertEquals(1, ((ChappeServer) server).connectionsInUse());
        assertTrue(silent.isConnected());
    }

    private static boolean idleWasClosed(Socket idle) throws IOException {
        LockSupport.parkNanos(300_000_000L);
        idle.setSoTimeout(200);
        try {
            return idle.getInputStream().read() == -1;
        } catch (java.net.SocketTimeoutException _) {
            return false;
        }
    }
}
