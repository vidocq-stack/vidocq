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

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * The text of a message read in parts, decoded frame by frame: the bytes of a character split between two frames, three
 * at most, wait for the second one. Used by the reading thread only.
 */
final class TextParts {

    private final CharsetDecoder decoder = StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);

    /** The first bytes of a character the last frame did not complete. */
    private ByteBuffer started = ByteBuffer.allocate(0);

    /**
     * The characters {@code payload} completes.
     *
     * @param last whether the message ends with it
     * @throws CharacterCodingException if the message is not UTF-8, or ends inside a character
     */
    String decode(ByteBuffer payload, boolean last) throws CharacterCodingException {
        ByteBuffer bytes = payload;
        if (started.hasRemaining()) {
            bytes = ByteBuffer.allocate(started.remaining() + payload.remaining())
                    .put(started)
                    .put(payload)
                    .flip();
        }
        // No UTF-8 sequence gives more characters than it has bytes: the output never overflows.
        var text = CharBuffer.allocate(bytes.remaining());
        CoderResult result = decoder.decode(bytes, text, last);
        if (result.isError()) result.throwException();
        started = ByteBuffer.allocate(bytes.remaining()).put(bytes).flip();
        return text.flip().toString();
    }
}
