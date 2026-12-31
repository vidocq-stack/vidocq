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
package io.vidocq.transport.chappe.websocket.internal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.*;

/**
 * What a client pays for a frame more than a server: a key drawn from a {@link SecureRandom}, and the payload masked
 * on a copy (RFC 6455 §5.3). The frames go to a channel that drops them.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class FrameMaskingBench {

    @Param({"64", "65536"})
    public int size;

    private final SecureRandom random = new SecureRandom();
    private final WritableByteChannel sink = new Sink();
    private ByteBuffer payload;

    @Setup
    public void setup() {
        payload = ByteBuffer.allocate(size);
    }

    @Benchmark
    public void serverFrame() throws IOException {
        WebSocketFrameWriter.writeFrame(sink, WebSocketFrame.OP_BINARY, payload.clear());
    }

    @Benchmark
    public void clientFrame() throws IOException {
        WebSocketFrameWriter.writeMaskedFrame(sink, true, WebSocketFrame.OP_BINARY, payload.clear());
    }

    /** The key alone, which does not depend on the size. */
    @Benchmark
    public int key() {
        return random.nextInt();
    }

    private static final class Sink implements WritableByteChannel {
        @Override
        public int write(ByteBuffer src) {
            int n = src.remaining();
            src.position(src.limit());
            return n;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // nothing to close
        }
    }
}
