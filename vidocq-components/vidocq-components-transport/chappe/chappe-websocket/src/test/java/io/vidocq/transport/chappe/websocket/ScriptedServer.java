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
package io.vidocq.transport.chappe.websocket;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.websocket.internal.WebSocketHandshake;

/**
 * A server on a plain socket that answers one client as a script says, right or wrong: what no real server does. The
 * end of the script closes the connection.
 */
final class ScriptedServer implements AutoCloseable {

    /** What the server does with its one client. */
    @FunctionalInterface
    interface Script {
        void run(Peer peer) throws Exception;
    }

    private final ServerSocket listener;
    private final CompletableFuture<Void> done = new CompletableFuture<>();

    ScriptedServer(Script script) throws IOException {
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            try (var socket = listener.accept()) {
                socket.setTcpNoDelay(true);
                script.run(new Peer(socket));
                done.complete(null);
            } catch (Exception | AssertionError e) {
                done.completeExceptionally(e);
            }
        });
    }

    URI uri(String pathAndQuery) {
        return URI.create(
                "ws://" + listener.getInetAddress().getHostAddress() + ":" + listener.getLocalPort() + pathAndQuery);
    }

    /** Waits for the end of the script, and throws what it threw. */
    void awaitScript() throws Exception {
        done.get(30, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws IOException {
        listener.close();
    }

    /** The client, seen from the server. */
    record Peer(Socket socket) {

        InputStream in() throws IOException {
            return socket.getInputStream();
        }

        OutputStream out() throws IOException {
            return socket.getOutputStream();
        }

        void write(String text) throws IOException {
            out().write(text.getBytes(StandardCharsets.ISO_8859_1));
        }

        void write(int... bytes) throws IOException {
            var wire = new byte[bytes.length];
            for (int i = 0; i < bytes.length; i++) wire[i] = (byte) bytes[i];
            out().write(wire);
        }

        /** Writes {@code text} again and again, with a pause after each, until the client leaves. */
        void writeForEver(String text, Duration pause) throws IOException {
            while (true) {
                write(text);
                LockSupport.parkNanos(pause.toNanos());
            }
        }

        /** The head of the client's request. */
        String readRequest() throws IOException {
            var head = new StringBuilder();
            while (head.indexOf("\r\n\r\n") < 0) {
                int b = in().read();
                if (b < 0) throw new IOException("the client left after " + head.length() + " bytes");
                head.append((char) b);
            }
            return head.toString();
        }

        /** Reads the request and accepts it, with {@code extra} header lines. */
        String accept(String extra) throws IOException {
            String request = readRequest();
            write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + WebSocketHandshake.computeAccept(header(request, "Sec-WebSocket-Key"))
                    + "\r\n" + extra + "\r\n");
            return request;
        }

        static String header(String head, String name) {
            return head.lines()
                    .filter(line -> line.startsWith(name + ": "))
                    .map(line -> line.substring(name.length() + 2))
                    .findFirst()
                    .orElseThrow();
        }

        /** The payload of the client's next frame, of at most 125 bytes, once unmasked; its first byte is checked. */
        byte[] readFrame(int firstByte) throws IOException {
            int first = in().read();
            if (first != firstByte) throw new IOException("frame 0x" + Integer.toHexString(first));
            int length = in().read();
            if ((length & 0x80) == 0) throw new IOException("an unmasked frame of the client");
            byte[] mask = in().readNBytes(4);
            byte[] payload = in().readNBytes(length & 0x7F);
            for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            return payload;
        }

        /** Whether the client closed the connection: nothing more comes from it, or it was reset. */
        boolean clientLeft() {
            try {
                socket.setSoTimeout(30_000);
                return in().read() < 0;
            } catch (java.net.SocketTimeoutException _) {
                return false;
            } catch (IOException _) {
                return true;
            }
        }
    }
}
