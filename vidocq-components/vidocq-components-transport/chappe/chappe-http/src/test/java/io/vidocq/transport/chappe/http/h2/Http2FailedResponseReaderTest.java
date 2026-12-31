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
package io.vidocq.transport.chappe.http.h2;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.http.ConnectionInfo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A response that fails once begun resets its stream, and the reset reaches a reader of the request
 * body on another thread, as a gRPC worker or a handler's own executor reads it (BUG-20261204-07).
 * Before the fix the stream was reset without being cancelled and dropped from the stream map, so
 * neither the reset nor the end of the connection woke a reader with no read timeout.
 */
@Timeout(30)
class Http2FailedResponseReaderTest {

    private static final int TYPE_RST_STREAM = 0x3;

    private final ByteArrayOutputStream wire = new ByteArrayOutputStream();
    private final AtomicReference<Thread> reader = new AtomicReference<>();
    private final AtomicReference<Throwable> readFailure = new AtomicReference<>();
    private volatile Supplier<InputStream> responseBody;

    private final Http2Connection connection = new Http2Connection(
            Channels.newChannel(new ByteArrayInputStream(new byte[0])),
            (WritableByteChannel) Channels.newChannel(wire),
            new ConnectionInfo(0, null, null, null),
            request -> {
                InputStream body = request.body().asInputStream();
                reader.set(Thread.ofVirtual().start(() -> {
                    try {
                        readFailure.set(new AssertionError("read " + body.read() + " instead of failing"));
                    } catch (Throwable t) {
                        readFailure.set(t);
                    }
                }));
                return Response.of(StatusCode.OK, Body.of(responseBody.get(), -1));
            },
            ServerConfig.DEFAULT,
            ByteBuffer.allocate(0));

    /** A stream whose request body never ends, with no read timeout: a gRPC stream's. */
    private static Http2Stream streamWithOpenBody(int streamId) {
        var stream = new Http2Stream(streamId, 65_535, 65_535);
        stream.open();
        stream.request().initStreamId(streamId);
        return stream;
    }

    /** A response body whose reads run {@code fail}, which throws. */
    private static InputStream failingWith(Runnable fail) {
        return new InputStream() {
            @Override
            public int read() {
                fail.run();
                return -1;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                return read();
            }
        };
    }

    private long rstStreamFrames(int streamId) {
        var frames = new ArrayList<int[]>();
        ByteBuffer bytes;
        synchronized (wire) {
            bytes = ByteBuffer.wrap(wire.toByteArray());
        }
        while (bytes.remaining() >= 9) {
            int length = ((bytes.get() & 0xFF) << 16) | ((bytes.get() & 0xFF) << 8) | (bytes.get() & 0xFF);
            int type = bytes.get() & 0xFF;
            bytes.get(); // flags
            int id = bytes.getInt() & 0x7FFF_FFFF;
            bytes.position(bytes.position() + length);
            frames.add(new int[] {type, id});
        }
        return frames.stream()
                .filter(f -> f[0] == TYPE_RST_STREAM && f[1] == streamId)
                .count();
    }

    private void assertReaderFailed() throws InterruptedException {
        Thread thread = reader.get();
        assertNotNull(thread, "the handler never ran");
        assertTrue(thread.join(Duration.ofSeconds(5)), "the body reader still waits after the stream was reset");
        assertInstanceOf(IOException.class, readFailure.get());
    }

    /** A response body that fails mid-send: RST_STREAM(INTERNAL_ERROR), and the reader fails at once. */
    @Test
    void aResponseThatFailsWakesTheBodyReaderOfItsStream() throws InterruptedException {
        responseBody = () -> failingWith(() -> {
            throw new IllegalStateException("the application aborted its body");
        });
        var stream = streamWithOpenBody(1);

        connection.dispatchStream(stream, true);

        assertReaderFailed();
        assertEquals(1, rstStreamFrames(1), "RST_STREAM frames");
    }

    /**
     * An error no handler catch takes (here a custom {@link Error} from the response body) still
     * resets the stream and wakes its reader before it goes up the handler thread.
     */
    @Test
    void anErrorOutOfTheResponseResetsTheStreamAndWakesTheReader() throws InterruptedException {
        var error = new Error("not an exception");
        responseBody = () -> failingWith(() -> {
            throw error;
        });
        var stream = streamWithOpenBody(3);

        assertSame(error, assertThrows(Error.class, () -> connection.dispatchStream(stream, true)));

        assertReaderFailed();
        assertEquals(1, rstStreamFrames(3), "RST_STREAM frames");
    }
}
