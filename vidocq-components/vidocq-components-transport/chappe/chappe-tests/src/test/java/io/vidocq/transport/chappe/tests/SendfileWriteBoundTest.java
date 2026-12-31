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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.http.HttpConnection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BUG-20261204-08: a file body sent with {@code sendfile} on a cleartext HTTP/1.1 connection is bounded by
 * {@code writeTimeout}, as every other write. It used to call {@code FileChannel.transferTo} unbounded: on a socket
 * the JDK made non-blocking (a virtual thread's), {@code transferTo} returns 0 while the client does not read, and the
 * loop retried with {@code Thread.yield()} for good, burning a core; on a blocking socket {@code sendfile} blocked
 * with no deadline. A file that shrank below the announced length made {@code transferTo} return 0 for good too.
 *
 * <p>The connection runs on a virtual thread, as the server runs it, and on a platform thread, whose socket stays
 * blocking. {@code idleTimeout} and {@code readTimeout} are far above {@code writeTimeout}, so a connection that ends
 * in time ended by the write bound.
 */
class SendfileWriteBoundTest {

    private static final Duration WRITE_TIMEOUT = Duration.ofMillis(500);
    private static final Duration LONG = Duration.ofSeconds(60);
    /** How long the connection may take to end once the write stalled: far above the bound, below the others. */
    private static final Duration PROMPTLY = Duration.ofSeconds(10);
    /** Far more than the socket buffers of both ends hold unread. */
    private static final long BIG_FILE = 64L * 1024 * 1024;

    @TempDir
    Path dir;

    @Test
    void aStalledSendfileOnAVirtualThreadIsCutAtTheWriteTimeout() throws Exception {
        assertStalledReaderIsCut(Thread.ofVirtual().name("connection-under-test"));
    }

    @Test
    void aStalledSendfileOnAPlatformThreadIsCutAtTheWriteTimeout() throws Exception {
        assertStalledReaderIsCut(Thread.ofPlatform().name("connection-under-test"));
    }

    @Test
    void aFileShorterThanAnnouncedEndsTheConnectionOnAVirtualThread() throws Exception {
        assertShrunkFileEndsTheConnection(Thread.ofVirtual().name("connection-under-test"));
    }

    @Test
    void aFileShorterThanAnnouncedEndsTheConnectionOnAPlatformThread() throws Exception {
        assertShrunkFileEndsTheConnection(Thread.ofPlatform().name("connection-under-test"));
    }

    @Test
    void aFileAtAnOffsetStillArrivesWhole() throws Exception {
        Path file = file("ranged.bin", 3L * 1024 * 1024);
        long offset = 12_345;
        long length = 2L * 1024 * 1024 + 7;
        try (var listener = listener();
                var client = connect(listener);
                var accepted = listener.accept()) {
            client.setSoTimeout((int) PROMPTLY.toMillis());
            Thread connection = start(
                    Thread.ofVirtual().name("connection-under-test"),
                    accepted,
                    _ -> fileResponse(Body.ofFile(file, offset, length)));
            sendGet(client);

            InputStream in = client.getInputStream();
            String head = readHead(in);
            assertTrue(head.contains("Content-Length: " + length), head);
            byte[] body = in.readNBytes((int) length);
            assertEquals(length, body.length, "the whole range arrives");
            for (int i = 0; i < body.length; i++) {
                if (body[i] != patternByte(offset + i)) {
                    fail("byte " + i + " of the range differs from the file");
                }
            }
            client.close();
            assertTrue(connection.join(PROMPTLY), "the connection ends once the client left");
        }
    }

    // -------------------------------------------------------------------------------------------

    /**
     * A client with a small receive buffer asks for a file far larger than the socket buffers and never reads: the
     * connection must end within {@link #PROMPTLY}, its socket closed, and the threads of the JVM must not have
     * spent the stall spinning.
     */
    private void assertStalledReaderIsCut(Thread.Builder threads) throws Exception {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        assumeTrue(mx.isThreadCpuTimeSupported() && mx.isThreadCpuTimeEnabled(), "thread CPU time is measured");
        Path file = sparseFile("big.bin", BIG_FILE);
        try (var listener = listener();
                var client = connect(listener);
                var accepted = listener.accept()) {
            long cpuBefore = cpuOfAllThreads(mx);
            long wallBefore = System.nanoTime();
            Thread connection = start(threads, accepted, _ -> fileResponse(Body.ofFile(file)));
            sendGet(client);
            try {
                boolean ended = connection.join(PROMPTLY);
                long wall = System.nanoTime() - wallBefore;
                long cpu = cpuOfAllThreads(mx) - cpuBefore;
                assertTrue(
                        cpu < wall / 2,
                        String.format(
                                Locale.ROOT,
                                "the threads spent %d ms of CPU over %d ms of stall: the sender spins",
                                cpu / 1_000_000,
                                wall / 1_000_000));
                assertTrue(ended, "the connection is still sending to a client that does not read");
                assertFalse(accepted.isOpen(), "the connection is closed");
                assertTrue(
                        wall >= WRITE_TIMEOUT.toNanos(),
                        "the stall lasted the write timeout before the connection ended");
            } finally {
                accepted.close(); // a connection that failed the test must not keep sending
            }
        }
    }

    /**
     * The file is cut to a quarter of its size once the response announced it: the connection sends what the file
     * still holds, then closes, so the client sees the body end before {@code Content-Length}.
     */
    private void assertShrunkFileEndsTheConnection(Thread.Builder threads) throws Exception {
        long announced = 4L * 1024 * 1024;
        long left = announced / 4;
        Path file = file("shrinking.bin", announced);
        try (var listener = listener();
                var client = connect(listener);
                var accepted = listener.accept()) {
            client.setSoTimeout((int) PROMPTLY.toMillis());
            Thread connection = start(threads, accepted, _ -> {
                Body body = Body.ofFile(file);
                truncate(file, left);
                return fileResponse(body);
            });
            sendGet(client);
            try {
                InputStream in = client.getInputStream();
                String head = readHead(in);
                assertTrue(head.contains("Content-Length: " + announced), head);
                long received = 0;
                byte[] buf = new byte[64 * 1024];
                int n;
                try {
                    while ((n = in.read(buf)) != -1) {
                        received += n;
                    }
                } catch (SocketTimeoutException _) {
                    fail("the connection neither sent the announced length nor closed (received " + received + ")");
                }
                assertEquals(left, received, "what the file still holds arrives, then the connection closes");
                assertTrue(connection.join(PROMPTLY), "the connection ended");
            } finally {
                accepted.close();
            }
        }
    }

    private static Response fileResponse(Body body) {
        return Response.builder()
                .status(StatusCode.OK)
                .header("Content-Type", "application/octet-stream")
                .body(body)
                .build();
    }

    private static Thread start(Thread.Builder threads, SocketChannel accepted, Handler handler) {
        return threads.start(new HttpConnection(accepted, handler, config())::run);
    }

    /** The sum of the CPU time of every live thread, carriers of virtual threads included. */
    private static long cpuOfAllThreads(ThreadMXBean mx) {
        long total = 0;
        for (long id : mx.getAllThreadIds()) {
            long cpu = mx.getThreadCpuTime(id);
            if (cpu > 0) total += cpu;
        }
        return total;
    }

    /** A file full of zeros that takes no disk space where the file system allows it. */
    private Path sparseFile(String name, long size) throws IOException {
        Path file = dir.resolve(name);
        try (var raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.setLength(size);
        }
        return file;
    }

    /** A file whose byte at position {@code p} is {@link #patternByte(long)}. */
    private Path file(String name, long size) throws IOException {
        Path file = dir.resolve(name);
        byte[] block = new byte[64 * 1024];
        try (var out = Files.newOutputStream(file)) {
            long written = 0;
            while (written < size) {
                int len = (int) Math.min(block.length, size - written);
                for (int i = 0; i < len; i++) {
                    block[i] = patternByte(written + i);
                }
                out.write(block, 0, len);
                written += len;
            }
        }
        return file;
    }

    private static byte patternByte(long position) {
        return (byte) (position % 251);
    }

    private static void truncate(Path file, long size) {
        try (var raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.setLength(size);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ServerSocketChannel listener() throws IOException {
        var listener = ServerSocketChannel.open();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        return listener;
    }

    /** A client whose small receive buffer the server fills quickly. */
    private static Socket connect(ServerSocketChannel listener) throws IOException {
        var client = new Socket();
        client.setReceiveBufferSize(4096);
        client.connect(new InetSocketAddress(
                InetAddress.getLoopbackAddress(), listener.socket().getLocalPort()));
        return client;
    }

    private static void sendGet(Socket client) throws IOException {
        var out = client.getOutputStream();
        out.write("GET /file HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** Reads up to the end of one head, {@code CRLF CRLF} included. */
    private static String readHead(InputStream in) throws IOException {
        var head = new StringBuilder();
        int b;
        while (!head.toString().endsWith("\r\n\r\n") && (b = in.read()) != -1) {
            head.append((char) b);
        }
        return head.toString();
    }

    /** The default configuration, with a short {@code writeTimeout} and long read and idle bounds. */
    private static ServerConfig config() {
        ServerConfig d = ServerConfig.DEFAULT;
        return new ServerConfig(
                d.host(),
                d.port(),
                d.backlog(),
                LONG,
                WRITE_TIMEOUT,
                LONG,
                d.maxRequestSize(),
                d.maxHeaderSize(),
                d.maxDrainSize(),
                null,
                d.clientAuth(),
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                false);
    }
}
