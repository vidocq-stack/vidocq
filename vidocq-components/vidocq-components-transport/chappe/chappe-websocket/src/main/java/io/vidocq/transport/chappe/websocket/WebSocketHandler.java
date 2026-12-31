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

import java.nio.ByteBuffer;

import io.vidocq.transport.chappe.api.Request;

/**
 * Handler for a WebSocket connection — RFC 6455.
 * <p>
 * All methods have an empty default implementation:
 * an application only needs to override the events it handles.
 * <p>
 * All callbacks for the same connection are invoked sequentially
 * on the connection's virtual thread: no synchronization is needed
 * to access state attached via {@link WebSocket#attribute(String, Object)}.
 *
 * <pre>{@code
 * var router = Router.builder()
 *     .add(WebSocketRoutes.webSocket("/echo", new WebSocketHandler() {
 *         @Override public void onText(WebSocket ws, String message) throws Exception {
 *             ws.sendText(message);
 *         }
 *     }))
 *     .build();
 * }</pre>
 */
public interface WebSocketHandler {

    /** Called once after a successful handshake, before the first frame. */
    default void onOpen(WebSocket ws, Request handshake)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /**
     * The connection never opened: on a server, the {@code 101} could not be written; on a client, {@link
     * WebSocketClient#connect} is about to throw {@code cause}. Called once, instead of {@link #onOpen}, and
     * no other callback follows: a handler releases here what it prepared for the connection.
     */
    default void onHandshakeFailed(Throwable cause) {}

    /** Complete text message (TEXT + CONTINUATION frames reassembled, UTF-8 validated). */
    default void onText(WebSocket ws, String message)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /**
     * Complete binary message (BINARY + CONTINUATION frames reassembled).
     * <p>
     * The {@link ByteBuffer} is in read mode (position = 0, limit = size);
     * it must not be retained beyond the callback — its content may be recycled.
     */
    default void onBinary(WebSocket ws, ByteBuffer data)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /**
     * Whether this handler takes the next fragmented message in parts, as its frames arrive, rather than whole. Asked
     * at the first frame of each fragmented message; the answer holds until its last frame. By default {@code false}.
     * <p>
     * A message in parts goes to {@link #onTextPart} or {@link #onBinaryPart}, one call per frame, and is held
     * nowhere: {@link WebSocket#maxMessageSize()} then bounds each frame, not their sum, and the message has no
     * deadline of its own, only the {@linkplain WebSocket#idleTimeout() idle timeout}. A handler that gathers the
     * parts bounds what it gathers. A message of one frame always goes to {@link #onText} or {@link #onBinary}.
     *
     * @param text {@code true} for a text message, {@code false} for a binary one
     */
    default boolean takesParts(WebSocket ws, boolean text) {
        return false;
    }

    /**
     * A part of a text message, when {@link #takesParts} asked for them. A character whose bytes are split between
     * two frames comes with the second one; a frame that completes no character makes no call, unless it is the last.
     *
     * @param last whether the message ends with this part, which may be empty
     */
    default void onTextPart(WebSocket ws, String part, boolean last)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /**
     * A part of a binary message, when {@link #takesParts} asked for them. As with {@link #onBinary}, the buffer must
     * not be retained beyond the callback.
     *
     * @param last whether the message ends with this part, which may be empty
     */
    default void onBinaryPart(WebSocket ws, ByteBuffer part, boolean last)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /**
     * Received PING frame. By default, the connection automatically replies with a PONG
     * carrying the same payload <em>before</em> this callback is invoked (RFC 6455 §5.5.2).
     * Override only for observability.
     */
    default void onPing(WebSocket ws, ByteBuffer payload)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /** Received PONG frame (response to a previous PING). */
    default void onPong(WebSocket ws, ByteBuffer payload)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /**
     * Received or inferred Close frame (close handshake completed / connection lost).
     * <p>
     * {@code code} is {@link CloseCodes#NO_STATUS_RCVD} if the peer did not send a code,
     * and {@link CloseCodes#ABNORMAL_CLOSURE} if the TCP connection was cut without a Close.
     */
    default void onClose(WebSocket ws, int code, String reason)
            throws Exception {} // NOSONAR java:S112 - an application callback may throw anything

    /**
     * Error while processing the connection (read/write, application callback).
     * Invoked before {@link #onClose}, which then reports an appropriate code, with two exceptions: an
     * {@link #onOpen} that throws gets {@code onError} and no {@code onClose}, and a failure of {@code onClose}
     * itself is reported after it. The I/O failure a {@link WebSocket#abort()} causes is not reported here.
     */
    default void onError(WebSocket ws, Throwable error) {}
}
