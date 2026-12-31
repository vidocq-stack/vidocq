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
package io.vidocq.jakartaee.foy.websocket;

import jakarta.websocket.EncodeException;
import jakarta.websocket.RemoteEndpoint;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.ByteBuffer;

/**
 * The blocking remote of a session (WEBSOCKET.md section 5.4): each send returns once its message is
 * written, or throws {@link IOException}. The partial sends write each part at once, and no other message lands
 * between two parts ({@link SendTurn}); the stream and the writer are buffered, and sent whole at {@code close()}.
 */
final class BasicRemote extends FoySession.Remote implements RemoteEndpoint.Basic {

    BasicRemote(FoySession session) {
        super(session);
    }

    @Override
    public void sendText(String text) throws IOException {
        session.writeMessage(FoySession.Frame.text(text));
    }

    @Override
    public void sendBinary(ByteBuffer data) throws IOException {
        session.writeMessage(FoySession.Frame.binary(data));
    }

    /**
     * Sends a part as a frame of its own. A message another thread sends meanwhile waits for the last part.
     *
     * @throws IllegalStateException when this thread is inside a binary message sent in parts
     */
    @Override
    public void sendText(String partialMessage, boolean isLast) throws IOException {
        FoySession.required(partialMessage, "text");
        session.writePart(SendTurn.Message.TEXT, isLast, peer -> peer.sendTextPart(partialMessage, isLast));
    }

    /**
     * As {@link #sendText(String, boolean)}, for bytes.
     *
     * @throws IllegalStateException when this thread is inside a text message sent in parts
     */
    @Override
    public void sendBinary(ByteBuffer partialByte, boolean isLast) throws IOException {
        FoySession.required(partialByte, "data");
        session.writePart(SendTurn.Message.BINARY, isLast, peer -> peer.sendBinaryPart(partialByte, isLast));
    }

    /** A stream whose bytes are sent as one binary message when it is closed. */
    @Override
    public OutputStream getSendStream() {
        return new ByteArrayOutputStream() {
            private boolean sent;

            @Override
            public void close() throws IOException {
                if (!sent) {
                    sent = true;
                    sendBinary(ByteBuffer.wrap(toByteArray()));
                }
            }
        };
    }

    /** A writer whose characters are sent as one text message when it is closed. */
    @Override
    public Writer getSendWriter() {
        return new StringWriter() {
            private boolean sent;

            @Override
            public void close() throws IOException {
                if (!sent) {
                    sent = true;
                    sendText(toString());
                }
            }
        };
    }

    /**
     * Sends what the encoder of {@code data}'s type gives; without one, a {@code String} or a boxed primitive as
     * text, a {@code ByteBuffer} or a {@code byte[]} as binary.
     *
     * @throws EncodeException for another type, or when the encoder fails
     */
    @Override
    public void sendObject(Object data) throws IOException, EncodeException {
        session.writeMessage(FoySession.Frame.of(session.encode(data)));
    }
}
