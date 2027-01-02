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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Objects;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code ServerConfig.writeTimeout} on HTTP/2 (CHAPPE-029): HTTP/2 twin of {@link WriteTimeoutTest}.
 *
 * <p>Each flush of the connection's frame buffer is bounded by {@code writeTimeout}. A peer that
 * stops reading makes a flush stall, and the whole multiplexed connection is then closed. A slow
 * reader that keeps draining, and a connection with nothing to write, are not cut.</p>
 *
 * <p>Every test that sends a large body first opens the flow-control windows to their maximum:
 * otherwise the server would stop at 64 KiB in its wait for a WINDOW_UPDATE, never in the socket
 * write, and {@code writeTimeout} would not be exercised.</p>
 */
class Http2WriteTimeoutTest {

    private static final Duration WRITE_TIMEOUT = Duration.ofMillis(400);

    /**
     * The bound of the slow-reader test.
     *
     * <p>Once the kernel buffers are full, a blocked write does not resume as the reader drains: the
     * kernel wakes the writer only when a large part of its send buffer is free again (on Linux
     * loopback, whose 64 KiB MTU sizes that buffer at 2 MiB from the start, about 1.4 MiB). A single
     * 16 KiB write therefore waits for the reader to drain about 1.4 MiB, however steadily it reads.
     * At {@link #SLOW_READER_CHUNK} every {@link #SLOW_READER_PAUSE_MS} ms (6.4 MiB/s) that wait is
     * about 240 ms (measured on Linux, JDK 25), eight times below this bound. The test used to read
     * 64 KiB every 100 ms: the wait was then 2.2 s, above the bound, and a healthy reader was cut as
     * soon as a 4 MiB body no longer fitted in the buffers, which depends on the machine.</p>
     *
     * <p>The wait and the length of the response both scale with the reader's rate, so a slower,
     * loaded machine keeps the ratio between them. The body, {@link #BIG}, is several times what the
     * buffers hold: the server's writes span about 4 s, twice this bound, which the test checks, so a
     * bound on the whole response instead of on each write would still be caught.</p>
     */
    private static final Duration SLOW_READER_WRITE_TIMEOUT = Duration.ofSeconds(2);

    private static final int SLOW_READER_CHUNK = 64 * 1024;
    private static final long SLOW_READER_PAUSE_MS = 10;

    /** The bound of the test of a reader slower than the kernel wakes a blocked write. */
    private static final Duration KERNEL_WAKE_WRITE_TIMEOUT = Duration.ofMillis(500);

    private static final long KERNEL_WAKE_PAUSE_MS = 50;
    private static final int SIX_MIB = 6 * 1024 * 1024;

    private static final int BIG = 32 * 1024 * 1024;
    private static final int ONE_MIB = 1024 * 1024;
    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    private static final int MAX_WINDOW = Integer.MAX_VALUE; // 2^31 - 1
    private static final int DEFAULT_WINDOW = 65_535;

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private Server server;

    /** When the server took the last bytes of {@code /slow}, from {@link System#nanoTime()}. */
    private volatile long slowBodyDrainedAt;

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

    /**
     * A peer that sends a request and then reads nothing makes the server's flush stall; after
     * {@code writeTimeout} the server closes the connection, so the peer sees a truncated body
     * then EOF, and the server still serves new connections.
     */
    @Test
    void aPeerThatStopsReadingIsCut() throws Exception {
        startServer(null, WRITE_TIMEOUT);
        try (var socket = new Socket()) {
            socket.setReceiveBufferSize(2048);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            assertCutAfterStall(socket);
        }
        assertSmallResponse(plainSocket());
    }

    /** The same over TLS (ALPN h2), where the writes go through the {@code SslHandler}. */
    @Test
    void aPeerThatStopsReadingIsCutOverTls() throws Exception {
        startServer(serverContext, WRITE_TIMEOUT);
        var socket = (SSLSocket) clientContext.getSocketFactory().createSocket();
        try (socket) {
            socket.setReceiveBufferSize(2048);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            handshakeH2(socket);
            assertCutAfterStall(socket);
        }
        var second = (SSLSocket) clientContext.getSocketFactory().createSocket();
        second.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
        handshakeH2(second);
        assertSmallResponse(second);
    }

    /**
     * A reader that drains 64 KiB every 10 ms makes progress, so it is never cut, although the
     * server's writes, which wait on it, span longer than {@code writeTimeout}.
     */
    @Test
    void aSlowButProgressingReaderIsNotCut() throws Exception {
        startServer(null, SLOW_READER_WRITE_TIMEOUT);
        // Default socket buffers: they hold a few MiB of the 32 MiB, so the flushes do wait on this reader.
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            socket.setSoTimeout(5_000);
            var h2 = H2TestConnection.over(socket);
            long start = System.nanoTime();
            requestWithOpenWindows(h2, "/slow");

            long received = readSlowly(h2, SLOW_READER_PAUSE_MS);
            assertEquals(BIG, received, "the whole body arrives, up to END_STREAM");
            // The server takes the last bytes of the body once all but its last flushes have gone out:
            // its writes waited on this reader for longer than writeTimeout, so a bound on the whole
            // response instead of on each write would have cut it.
            Duration writing = Duration.ofNanos(slowBodyDrainedAt - start);
            assertTrue(
                    writing.compareTo(SLOW_READER_WRITE_TIMEOUT) > 0,
                    "the server's writes must wait on the reader for longer than writeTimeout, they took " + writing);
        }
    }

    /**
     * A reader slower than the kernel wakes a blocked write is not cut (BUG-20270102-07). Once the send buffer is
     * full, Linux wakes a blocked write only when about a third of it is free again, about 1.4 MiB on loopback: at
     * 64 KiB every 50 ms (1.28 MiB/s) a flush waited about 1.1 s for this reader, over twice the 500 ms bound, and the
     * connection was closed as soon as the buffers filled. The probe of the blocked write, every 125 ms here, brings
     * that wait to about 175 ms. The body, 6 MiB, is larger than what the buffers hold.
     */
    @Test
    void aReaderSlowerThanTheKernelWakesAWriteIsNotCut() throws Exception {
        startServer(null, KERNEL_WAKE_WRITE_TIMEOUT);
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            socket.setSoTimeout(5_000);
            var h2 = H2TestConnection.over(socket);
            requestWithOpenWindows(h2, "/six");

            assertEquals(SIX_MIB, readSlowly(h2, KERNEL_WAKE_PAUSE_MS), "the whole body arrives, up to END_STREAM");
        }
    }

    /** With nothing to write, no flush runs, so a quiet connection outlives several {@code writeTimeout}s. */
    @Test
    void aQuietConnectionIsNotCut() throws Exception {
        startServer(null, WRITE_TIMEOUT);
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, requestHeaders("GET", "/small"));
            h2.flush();
            assertEquals(new Reply("200", "small"), h2.reply(1));

            Thread.sleep(3 * WRITE_TIMEOUT.toMillis()); // NOSONAR java:S2925 - a quiet connection is the scenario

            h2.headers(3, true, requestHeaders("GET", "/small"));
            h2.flush();
            assertEquals(new Reply("200", "small"), h2.reply(3), "the quiet connection still serves requests");
        }
    }

    /**
     * A zero {@code writeTimeout} means no bound, as for the other timeouts: the flushes run
     * unbounded, where a watchdog armed with zero would close the connection at once.
     */
    @Test
    void aZeroWriteTimeoutIsNoBound() throws Exception {
        startServer(null, Duration.ZERO);
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            socket.setSoTimeout(5_000);
            var h2 = H2TestConnection.over(socket);
            requestWithOpenWindows(h2, "/mib");

            long received = 0;
            boolean ended = false;
            while (!ended) {
                Frame f;
                try {
                    f = h2.read();
                } catch (EOFException e) {
                    throw new AssertionError("the connection was closed after " + received + " bytes", e);
                }
                if (f.type() == TYPE_GOAWAY || f.type() == TYPE_RST_STREAM) {
                    fail("the response was cut after " + received + " bytes (frame type " + f.type() + ")");
                }
                if (f.streamId() != 1) continue;
                if (f.type() == TYPE_DATA) received += f.payload().length;
                ended = f.endStream();
            }
            assertEquals(ONE_MIB, received, "the whole body arrives, up to END_STREAM");
        }
    }

    // -------------------------------------------------------------------------

    private void startServer(SSLContext tls, Duration writeTimeout) {
        byte[] big = new byte[BIG];
        byte[] mib = new byte[ONE_MIB];
        var builder = Server.builder()
                .port(0)
                .writeTimeout(writeTimeout)
                .idleTimeout(Duration.ofSeconds(30)) // keep the unrelated idle timeout out of the way
                .handler(req -> switch (req.path()) {
                    case "/big" -> octets(Body.of(big));
                    case "/slow" -> octets(Body.of(new DrainClock(big), big.length));
                    case "/six" -> octets(Body.of(new byte[SIX_MIB]));
                    case "/mib" -> octets(Body.of(mib));
                    default -> Response.ok("small");
                });
        if (tls != null) builder.tls(tls);
        server = builder.build();
        server.start();
    }

    private static Response octets(Body body) {
        return Response.builder()
                .status(StatusCode.OK)
                .header("Content-Type", "application/octet-stream")
                .body(body)
                .build();
    }

    /**
     * A body the server reads as it sends it, which records in {@link #slowBodyDrainedAt} when the
     * server took its last byte: the server reads a next chunk only once the previous flushes have
     * gone out, so that time tells how long its writes waited on the reader.
     */
    private final class DrainClock extends InputStream {

        private final byte[] bytes;
        private int position;

        DrainClock(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, target.length);
            if (position == bytes.length) return -1;
            int n = Math.min(length, bytes.length - position);
            System.arraycopy(bytes, position, target, offset, n);
            position += n;
            if (position == bytes.length) slowBodyDrainedAt = System.nanoTime();
            return n;
        }
    }

    /**
     * Reads the frames of stream 1 to its END_STREAM, pausing {@code pauseMs} after each
     * {@link #SLOW_READER_CHUNK} of DATA; fails when the server ends the connection or the stream first.
     *
     * @return the DATA bytes of stream 1
     */
    private static long readSlowly(H2TestConnection h2, long pauseMs) throws IOException, InterruptedException {
        long received = 0;
        long sinceSleep = 0;
        boolean ended = false;
        while (!ended) {
            Frame f;
            try {
                f = h2.read();
            } catch (EOFException e) {
                throw new AssertionError("the slow reader was cut after " + received + " bytes", e);
            }
            if (f.type() == TYPE_GOAWAY || f.type() == TYPE_RST_STREAM) {
                fail("the slow reader was cut after " + received + " bytes (frame type " + f.type() + ")");
            }
            if (f.streamId() != 1) continue;
            if (f.type() == TYPE_DATA) {
                received += f.payload().length;
                sinceSleep += f.payload().length;
                if (sinceSleep >= SLOW_READER_CHUNK) {
                    sinceSleep = 0;
                    Thread.sleep(pauseMs); // NOSONAR java:S2925 - a slow reader is the scenario
                }
            }
            ended = f.endStream();
        }
        return received;
    }

    private Socket plainSocket() throws IOException {
        var socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
        return socket;
    }

    private static void handshakeH2(SSLSocket socket) throws IOException {
        var params = socket.getSSLParameters();
        params.setApplicationProtocols(new String[] {"h2"});
        socket.setSSLParameters(params);
        socket.setSoTimeout(5_000);
        socket.startHandshake();
        assertEquals("h2", socket.getApplicationProtocol(), "ALPN must select h2");
    }

    /**
     * Requests {@code /big}, reads nothing for 3 s, then drains to EOF: the server must have closed
     * the connection, so EOF arrives before the 10 s read timeout and with less than the body.
     */
    private void assertCutAfterStall(Socket socket) throws Exception {
        var h2 = H2TestConnection.over(socket);
        requestWithOpenWindows(h2, "/big");

        // read nothing: a flush stalls well past writeTimeout
        Thread.sleep(3_000); // NOSONAR java:S2925 - a stalled reader is the scenario

        socket.setSoTimeout(10_000);
        long received = 0;
        try {
            while (true) {
                Frame f = h2.read();
                if (f.type() == TYPE_DATA) received += f.payload().length;
            }
        } catch (EOFException _) {
            // the server closed the connection
        } catch (SocketTimeoutException _) {
            fail("the server never closed the connection: the HTTP/2 write was not bounded (received " + received
                    + " bytes)");
        }
        assertTrue(received < BIG, "expected a truncated body, but received all " + received + " bytes");
    }

    /** Preface, SETTINGS with the largest stream window, the largest connection window, then a GET. */
    private static void requestWithOpenWindows(H2TestConnection h2, String path) throws IOException {
        h2.preface();
        h2.frame(
                TYPE_SETTINGS,
                0,
                0,
                ByteBuffer.allocate(6)
                        .putShort((short) SETTINGS_INITIAL_WINDOW_SIZE)
                        .putInt(MAX_WINDOW)
                        .array());
        h2.frame(
                TYPE_WINDOW_UPDATE,
                0,
                0,
                ByteBuffer.allocate(4).putInt(MAX_WINDOW - DEFAULT_WINDOW).array());
        h2.headers(1, true, requestHeaders("GET", path));
        h2.flush();
    }

    /** A new connection still gets a normal small response. */
    private static void assertSmallResponse(Socket socket) throws IOException {
        try (socket) {
            socket.setSoTimeout(5_000);
            var h2 = H2TestConnection.over(socket);
            h2.preface();
            h2.frame(TYPE_SETTINGS, 0, 0, new byte[0]);
            h2.headers(1, true, requestHeaders("GET", "/small"));
            h2.flush();
            assertEquals(new Reply("200", "small"), h2.reply(1));
        }
    }
}
