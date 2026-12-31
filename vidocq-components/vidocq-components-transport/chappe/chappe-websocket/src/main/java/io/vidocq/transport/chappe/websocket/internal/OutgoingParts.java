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
import java.nio.charset.StandardCharsets;

/**
 * The message this side is sending in parts, if any: no other data frame goes between two of them (RFC 6455 §5.4).
 * Used under the write lock of the connection only.
 */
final class OutgoingParts {

    private static final int NONE = -1;

    /** The opcode of the message, {@link #NONE} between two messages. */
    private int message = NONE;

    /** The first half of a surrogate pair, which ended the last part; {@code 0} for none. */
    private char half;

    /** @throws IllegalStateException while a message in parts has not ended */
    void requireNone() {
        if (message != NONE) throw notEnded();
    }

    /**
     * The opcode of the next part of a message.
     *
     * @param opcode the message's own: text or binary
     * @throws IllegalStateException while a message of the other kind has not ended
     */
    int next(int opcode, boolean last) {
        if (message != NONE && message != opcode) throw notEnded();
        int frame = message == NONE ? opcode : WebSocketFrame.OP_CONTINUATION;
        message = last ? NONE : opcode;
        return frame;
    }

    /** The bytes of a part of a text, without the first half of a pair the next part completes. */
    ByteBuffer encode(String part, boolean last) {
        String text = half == 0 ? part : half + part;
        half = 0;
        int end = text.length();
        if (!last && end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
            half = text.charAt(end);
        }
        return StandardCharsets.UTF_8.encode(text.substring(0, end));
    }

    private static IllegalStateException notEnded() {
        return new IllegalStateException("A message sent in parts has not ended");
    }
}
