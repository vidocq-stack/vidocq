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
package io.vidocq.transport.chappe.grpc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

import org.junit.jupiter.api.Test;

/**
 * Once a read of a gRPC message stream failed, the stream cannot be read past it (BUG-20261210-76): an invalid
 * compression flag consumed one byte, and a handler that caught the error and read again parsed misaligned bytes; a
 * truncated frame was followed by a clean end of stream.
 */
class GrpcFrameReaderTest {

    @Test
    void aReadAfterAnInvalidCompressionFlagFailsTheSameWay() {
        var reader = new GrpcFrameReader();
        var body = new ByteArrayInputStream(new byte[] {2, 0, 0, 0, 0, 0, 0, 0, 0, 0});

        var first = assertThrows(GrpcFrameException.class, () -> reader.readMessage(body));
        var later = assertThrows(GrpcFrameException.class, () -> reader.readMessage(body));

        assertEquals("Invalid gRPC compression flag: 2", first.getMessage());
        assertEquals(first.getMessage(), later.getMessage());
        assertEquals(9, body.available(), "nothing more was read");
    }

    @Test
    void aReadAfterATruncatedFrameDoesNotSeeACleanEnd() {
        var reader = new GrpcFrameReader();
        var body = new ByteArrayInputStream(new byte[] {0, 0, 0});

        var first = assertThrows(EOFException.class, () -> reader.readMessage(body));
        var later = assertThrows(IOException.class, () -> reader.readMessage(body));

        assertTrue(later.getMessage().contains(first.getMessage()), later.getMessage());
        assertSame(first, later.getCause());
    }

    @Test
    void aCompressedMessageWithoutADecompressorStaysRefused() {
        var reader = new GrpcFrameReader();
        var body = new ByteArrayInputStream(GrpcFrameWriter.encode(new byte[4], true));

        assertThrows(GrpcFrameException.class, () -> reader.readMessage(body));
        assertThrows(GrpcFrameException.class, () -> reader.readMessage(body));
    }

    @Test
    void aFailureOfTheStreamStaysAFailure() {
        var reader = new GrpcFrameReader();
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                throw new IOException("connection reset");
            }
        };

        var first = assertThrows(IOException.class, () -> reader.readMessage(broken));
        var later = assertThrows(IOException.class, () -> reader.readMessage(new ByteArrayInputStream(new byte[0])));

        assertSame(first, later.getCause());
    }

    /**
     * A text-mode body that is not base64 threw {@link IllegalArgumentException} out of the constructor of the call,
     * which reset the stream: it reads as a framing error, at every read.
     */
    @Test
    void aTextBodyThatIsNotBase64ReadsAsAFramingError() throws IOException {
        var stream = new Http2Stream(1, 65_535, 65_535);
        stream.open();
        stream.offerData(ByteBuffer.wrap("not base64 !".getBytes(StandardCharsets.US_ASCII)));
        stream.signalEndStream();

        var call = new GrpcWebCallImpl(stream, stream.request(), connection(), GrpcWebDispatch.Mode.TEXT);

        var first = assertThrows(GrpcFrameException.class, call::receive);
        var later = assertThrows(GrpcFrameException.class, call::receive);
        assertTrue(first.getMessage().startsWith("gRPC-Web text body is not valid base64"), first.getMessage());
        assertInstanceOf(GrpcFrameException.class, later);
        assertEquals(first.getMessage(), later.getMessage());
    }

    private static Http2Connection connection() {
        return new Http2Connection(
                Channels.newChannel(new ByteArrayInputStream(new byte[0])),
                Channels.newChannel(new ByteArrayOutputStream()),
                new ConnectionInfo(0, null, null, null),
                _ -> Response.ok("unused"),
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(0));
    }
}
