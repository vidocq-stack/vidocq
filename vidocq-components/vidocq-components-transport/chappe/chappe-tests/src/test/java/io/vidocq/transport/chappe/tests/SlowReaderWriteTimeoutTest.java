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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An HTTP/1.1 client that reads steadily but more slowly than the kernel wakes a blocked write is not cut by
 * {@code writeTimeout} (BUG-20270102-07).
 *
 * <p>Once the send buffer is full, Linux wakes a blocked write only when about a third of it is free again, about
 * 1.4 MiB on loopback. This reader drains 64 KiB every 50 ms (1.28 MiB/s): without a probe a write waits about
 * 1.1 s for it, over twice the {@link #WRITE_TIMEOUT} of 500 ms, and the client was cut as soon as the buffers
 * filled. The probe of the blocked write, every 125 ms here, brings that wait to about 175 ms. The body, 6 MiB, is
 * larger than what the buffers hold, so the writes do wait on the reader.</p>
 */
class SlowReaderWriteTimeoutTest {

    private static final Duration WRITE_TIMEOUT = Duration.ofMillis(500);
    private static final int BODY = 6 * 1024 * 1024;
    private static final int CHUNK = 64 * 1024;
    private static final long PAUSE_MS = 50;

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private Server server;

    @BeforeAll
    static void tls() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void aSlowReaderOfABodyInMemoryIsNotCut() throws IOException {
        startServer(null, Body.of(new byte[BODY]));
        try (var socket = plainSocket()) {
            assertEquals(BODY, readSlowly(socket), "the whole body arrives");
        }
    }

    /** A file body goes through {@code sendfile}, which gives back to a bounded write once the send buffer is full. */
    @Test
    void aSlowReaderOfAFileIsNotCut(@TempDir Path dir) throws IOException {
        Path file = Files.write(dir.resolve("big.bin"), new byte[BODY]);
        startServer(null, Body.ofFile(file));
        try (var socket = plainSocket()) {
            assertEquals(BODY, readSlowly(socket), "the whole file arrives");
        }
    }

    /** Over TLS one write sends a whole buffer of records: the probe wakes each of its writes to the socket. */
    @Test
    void aSlowReaderOverTlsIsNotCut() throws IOException {
        startServer(serverContext, Body.of(new byte[BODY]));
        var socket = (SSLSocket) clientContext.getSocketFactory().createSocket();
        try (socket) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            socket.setSoTimeout(5_000);
            socket.startHandshake();
            assertEquals(BODY, readSlowly(socket), "the whole body arrives");
        }
    }

    private void startServer(SSLContext tls, Body body) {
        var builder = Server.builder()
                .port(0)
                .writeTimeout(WRITE_TIMEOUT)
                .idleTimeout(Duration.ofSeconds(30)) // keep the unrelated idle timeout out of the way
                .handler(_ -> Response.builder()
                        .status(StatusCode.OK)
                        .header("Content-Type", "application/octet-stream")
                        .body(body)
                        .build());
        if (tls != null) builder.tls(tls);
        server = builder.build();
        server.start();
    }

    private Socket plainSocket() throws IOException {
        var socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
        socket.setSoTimeout(5_000);
        return socket;
    }

    /**
     * Sends a GET that closes the connection after the response, reads the head, then the body {@link #CHUNK} at a
     * time with a pause of {@link #PAUSE_MS} after each, to the end of the stream.
     *
     * @return the bytes of the body received before the end of the stream
     */
    private static long readSlowly(Socket socket) throws IOException {
        var out = socket.getOutputStream();
        out.write("GET / HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = socket.getInputStream();
        skipHead(in);
        byte[] buffer = new byte[16 * 1024];
        long body = 0;
        long sincePause = 0;
        try {
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                body += n;
                sincePause += n;
                if (sincePause >= CHUNK) {
                    sincePause = 0;
                    pause();
                }
            }
        } catch (IOException e) {
            throw new AssertionError("the slow reader was cut after " + body + " bytes of the body", e);
        }
        return body;
    }

    private static void skipHead(InputStream in) throws IOException {
        int matched = 0;
        while (matched < 4) {
            int b = in.read();
            if (b < 0) fail("the connection ended inside the response head");
            boolean expected = (matched % 2 == 0) ? b == '\r' : b == '\n';
            if (expected) {
                matched++;
            } else {
                matched = b == '\r' ? 1 : 0;
            }
        }
    }

    private static void pause() {
        try {
            Thread.sleep(PAUSE_MS); // NOSONAR java:S2925 - a slow reader is the scenario
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
