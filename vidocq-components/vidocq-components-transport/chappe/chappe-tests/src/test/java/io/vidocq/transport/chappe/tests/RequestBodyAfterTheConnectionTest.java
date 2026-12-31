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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A request body read after its connection ended fails, and never reads the connection's buffer: the buffer goes back
 * to the server's pool, and the next connection reads its request and writes its response through it
 * (BUG-20261205-105). A handler that answered before it read its body, on a connection that closes after the
 * response, read whatever that buffer then held: another client's response, {@code Set-Cookie} included.
 */
@Timeout(60)
class RequestBodyAfterTheConnectionTest {

    private static final int FILL = 64 * 1024;
    private static final int FILLS = 24; // 1.5 MiB, past the drain budget (1 MiB)
    /** Another client's answer, larger than a connection buffer: whatever buffer it goes through, it fills. */
    private static final byte[] VICTIM = "VICTIM-SECRET body ".repeat(4096).getBytes(StandardCharsets.US_ASCII);

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @ParameterizedTest(name = "chunked={0}")
    @ValueSource(booleans = {false, true})
    void aBodyReadAfterItsConnectionEndedFailsAndReadsNoOtherConnection(boolean chunked) throws Exception {
        var connectionsEnded = new CountDownLatch(1);
        var outcome = new CompletableFuture<String>();
        server = Server.builder()
                .port(0)
                .handler(req -> {
                    if (req.path().equals("/early")) {
                        InputStream body = req.body().asInputStream();
                        Thread.ofVirtual().start(() -> outcome.complete(readAfter(connectionsEnded, body)));
                        return Response.ok("ok"); // answered before the body was read
                    }
                    return Response.builder()
                            .status(io.vidocq.transport.chappe.api.StatusCode.OK)
                            .header("Set-Cookie", "session=VICTIM-SECRET-COOKIE")
                            // streamed: written through the connection's buffers
                            .body(Body.of(new ByteArrayInputStream(VICTIM), -1))
                            .build();
                })
                .build();
        server.start();

        try (var first = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            first.setSoTimeout(20_000);
            OutputStream out = first.getOutputStream();
            out.write(("POST /early HTTP/1.1\r\nHost: x\r\nConnection: close\r\n"
                            + (chunked ? "Transfer-Encoding: chunked\r\n" : "Content-Length: 3000000\r\n")
                            + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            byte[] fill = new byte[FILL];
            Arrays.fill(fill, (byte) 'a');
            for (int i = 0; i < FILLS; i++) {
                if (chunked) out.write((Integer.toHexString(FILL) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(fill);
                if (chunked) out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.flush();
            first.shutdownOutput();
            first.getInputStream().readAllBytes(); // the connection ended
        }
        try (var other = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            other.setSoTimeout(20_000);
            other.getOutputStream()
                    .write("GET /victim HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
            String answer = new String(other.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(answer.contains("VICTIM-SECRET body"), answer);
        }
        connectionsEnded.countDown();
        assertEquals("read=0 failed=true foreign=false", outcome.get(20, TimeUnit.SECONDS));
    }

    /**
     * Reads {@code body} once {@code start} opened: how many bytes it read, whether a read failed, and whether a byte
     * was not the client's.
     */
    private static String readAfter(CountDownLatch start, InputStream body) {
        boolean foreign = false;
        boolean failed = false;
        long read = 0;
        try {
            if (!start.await(30, TimeUnit.SECONDS)) return "never started";
            byte[] buf = new byte[8192];
            int n;
            while ((n = body.read(buf)) != -1) {
                for (int i = 0; i < n; i++) foreign |= buf[i] != 'a';
                read += n;
            }
        } catch (IOException _) {
            failed = true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
        return "read=" + read + " failed=" + failed + " foreign=" + foreign;
    }
}
