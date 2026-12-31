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
package io.vidocq.transport.chappe.http;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.Arrays;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.sun.management.UnixOperatingSystemMXBean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The server side of TLS over a real loopback socket: the handshake fed with any bytes, and the read loop fed with any
 * real records then any bytes once a real client has shaken hands. The records themselves are the JDK's to decode; what is fuzzed is the loop
 * that moves them. Both may only end, or refuse with an {@link IOException}.
 */
class SslHandlerFuzzTest {

    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(2);

    private static TlsLoopback loopback;

    @BeforeAll
    static void listen() throws Exception {
        loopback = new TlsLoopback();
    }

    @AfterAll
    static void stop() throws IOException {
        loopback.close();
    }

    @FuzzTest(maxDuration = "1m")
    void handshake(byte[] input) throws IOException {
        try (var client = loopback.connect();
                var channel = loopback.listener.accept();
                var server = new SslHandler(channel, serverEngine(), HANDSHAKE_TIMEOUT)) {
            send(client, input);
            try {
                server.doHandshake(HANDSHAKE_TIMEOUT);
            } catch (IOException _) {
                // the documented refusal
            }
        }
    }

    @FuzzTest(maxDuration = "1m")
    void afterHandshake(byte[] input) throws IOException, InterruptedException {
        exchange(input);
    }

    /**
     * Shakes hands, sends the start of the input through TLS and the rest raw on the socket, and returns what the server
     * read. The first byte of the input, times 128, is the length of the part sent through TLS.
     */
    private static byte[] exchange(byte[] input) throws IOException, InterruptedException {
        int split = input.length == 0 ? 0 : Math.min(1 + 128 * (input[0] & 0xFF), input.length);
        var valid = Arrays.copyOfRange(input, Math.min(1, split), split);
        var junk = Arrays.copyOfRange(input, split, input.length);
        var received = new ByteArrayOutputStream();
        // Connected through a channel: a java.net.Socket connecting inside a target is what Jazzer reports as SSRF.
        try (var connected = loopback.connect();
                var channel = loopback.listener.accept();
                var server = new SslHandler(channel, serverEngine(), HANDSHAKE_TIMEOUT)) {
            var plain = connected.socket();
            var client = Thread.ofVirtual().start(() -> shakeHandsThenSend(plain, valid, junk));
            try {
                server.doHandshake(HANDSHAKE_TIMEOUT);
                var sink = ByteBuffer.allocate(4096);
                while (server.read(sink) >= 0) {
                    received.write(sink.array(), 0, sink.position());
                    sink.clear();
                }
            } catch (IOException _) {
                // the documented refusal
            } finally {
                client.join();
            }
        }
        return received.toByteArray();
    }

    @Test
    void whatIsSentThroughTlsReachesTheRead() throws Exception {
        assertArrayEquals("hello".getBytes(US_ASCII), exchange("\u0001hello".getBytes(US_ASCII)));
    }

    @Test
    void aThousandRefusedHandshakesLeaveNoDescriptorOpen() throws IOException {
        var system = (UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        byte[] garbage = {0x16, 0x03, 0x01, 0x00, 0x05, 1, 2, 3, 4, 5};
        handshake(garbage);
        long before = system.getOpenFileDescriptorCount();
        for (int i = 0; i < 1000; i++) {
            handshake(garbage);
        }
        long left = system.getOpenFileDescriptorCount() - before;
        assertTrue(left < 50, () -> left + " descriptors left open");
    }

    private static SSLEngine serverEngine() {
        var engine = loopback.context.createSSLEngine();
        engine.setUseClientMode(false);
        return engine;
    }

    private static void send(SocketChannel client, byte[] bytes) throws IOException {
        var source = ByteBuffer.wrap(bytes);
        while (source.hasRemaining()) {
            client.write(source);
        }
        client.shutdownOutput();
    }

    private static void shakeHandsThenSend(Socket plain, byte[] valid, byte[] junk) {
        try {
            try {
                var tls = (SSLSocket)
                        loopback.context.getSocketFactory().createSocket(plain, "localhost", plain.getPort(), false);
                tls.startHandshake();
                tls.getOutputStream().write(valid);
                tls.getOutputStream().flush();
                plain.getOutputStream().write(junk);
            } finally {
                plain.shutdownOutput(); // whatever failed, the server's read must end
            }
        } catch (IOException _) {
            // the server refused first
        }
    }
}
