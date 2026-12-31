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
package io.vidocq.transport.chappe.bench;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;

import org.openjdk.jmh.annotations.*;

/**
 * One binary message echoed by Chappe's WebSocket server, over a loopback socket. The client is a plain socket that
 * sends the same masked frame each time, so that the figures move with the server's frame codec alone.
 */
@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(3)
public class WebSocketEchoBench {

    private static final byte[] MASK = {0x12, 0x34, 0x56, 0x78};

    @Param({"64", "65536"})
    public int size;

    private Server server;
    private Socket socket;
    private DataInputStream in;
    private byte[] frame;
    private byte[] echo;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        server = Server.builder()
                .port(0)
                .handler(Router.builder()
                        .add(WebSocketRoutes.webSocket("/echo", new WebSocketHandler() {
                            @Override
                            public void onBinary(WebSocket ws, ByteBuffer data) throws Exception {
                                ws.sendBinary(data);
                            }
                        }))
                        .build())
                .build();
        server.start();

        socket = new Socket("127.0.0.1", server.port());
        socket.setTcpNoDelay(true);
        in = new DataInputStream(new java.io.BufferedInputStream(socket.getInputStream(), 64 * 1024));
        socket.getOutputStream()
                .write(("GET /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                                + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
        skipHead();
        frame = maskedFrame(size);
        echo = new byte[frame.length - MASK.length];
    }

    private void skipHead() throws IOException {
        int matched = 0;
        while (matched < 4) {
            int b = in.readUnsignedByte();
            if (b == "\r\n\r\n".charAt(matched)) matched++;
            else matched = b == '\r' ? 1 : 0;
        }
    }

    private static byte[] maskedFrame(int size) {
        var buffer = ByteBuffer.allocate(14 + size).put((byte) 0x82);
        if (size < 126) buffer.put((byte) (0x80 | size));
        else if (size <= 0xFFFF) buffer.put((byte) (0x80 | 126)).putShort((short) size);
        else buffer.put((byte) (0x80 | 127)).putLong(size);
        buffer.put(MASK);
        for (int i = 0; i < size; i++) buffer.put((byte) (i ^ MASK[i & 3]));
        var frame = new byte[buffer.position()];
        buffer.flip().get(frame);
        return frame;
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        socket.close();
        server.stop();
    }

    @Benchmark
    public byte[] echo() throws IOException {
        socket.getOutputStream().write(frame);
        in.readFully(echo);
        return echo;
    }
}
