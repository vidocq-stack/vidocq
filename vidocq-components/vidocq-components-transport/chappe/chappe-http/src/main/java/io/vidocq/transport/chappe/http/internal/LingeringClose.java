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
package io.vidocq.transport.chappe.http.internal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import io.vidocq.transport.chappe.http.BoundedReads;

/**
 * Lingering close (RFC 9112 §9.6). With request bytes still unread in the
 * receive buffer, a plain {@code close()} makes the TCP stack answer with a
 * reset, and the reset destroys the response the client has not read yet.
 * So the server half-closes (its last bytes are followed by a FIN), drains what
 * the client still sends within a bounded budget, and only then closes.
 * <p>
 * In a package exported to {@code io.vidocq.transport.chappe.core} alone: HTTP/1.1, TLS and HTTP/2 of this module share it, and
 * it is no API.
 */
public final class LingeringClose {

    /** How long, and how much, the server drains before its full close. */
    public static final Duration TIME = Duration.ofSeconds(2);

    public static final long MAX_BYTES = 1024L * 1024;

    // The first half of a lingering close over TLS: close_notify, then the drain. Set by the TLS transport of this
    // module when its class is initialised, so before any of its instances can reach drainBeforeClose.
    private static final AtomicReference<BiConsumer<ReadableByteChannel, ByteBuffer>> TLS_DRAIN =
            new AtomicReference<>();

    private LingeringClose() {}

    /**
     * Sets, once, how a TLS transport sends its close_notify, then drains: by the TLS transport of this module. Setting
     * the same hook again changes nothing.
     *
     * @throws IllegalStateException when another hook is set already: it stays, and the caller must not believe its
     *     own in place (BUG-20261211-14)
     */
    public static void drainTlsWith(BiConsumer<ReadableByteChannel, ByteBuffer> drain) {
        var previous = TLS_DRAIN.compareAndExchange(null, java.util.Objects.requireNonNull(drain));
        if (previous != null && !previous.equals(drain)) {
            throw new IllegalStateException("A TLS lingering close is set already: " + previous);
        }
    }

    /**
     * The first half of a lingering close of a connection's transport, as the HTTP/1.1 connection does it: a
     * {@link SocketChannel} is half-closed and drained, a TLS transport sends its close_notify first, any other channel
     * is left as it is. The HTTP/2 connection runs it after the GOAWAY of a connection error, so that the frames of the
     * peer still unread do not turn the close into a reset that destroys the GOAWAY (BUG-20261211-05). Does not close
     * the channel: the caller does.
     *
     * @param transport the channel the connection reads from
     * @param buffer    scratch room for the bytes drained, which are dropped
     */
    public static void drainBeforeClose(ReadableByteChannel transport, ByteBuffer buffer) {
        if (transport instanceof SocketChannel channel) {
            halfCloseAndDrain(channel, buffer);
            return;
        }
        var tls = TLS_DRAIN.get();
        if (tls != null) tls.accept(transport, buffer);
    }

    /**
     * Half-closes {@code channel}, then reads and discards input until the peer's
     * EOF, {@link #TIME} or {@link #MAX_BYTES}, whichever comes first. Does not
     * close the channel: the caller does. Over TLS the bytes are ciphertext and
     * are discarded without decryption: only their arrival matters.
     */
    public static void halfCloseAndDrain(SocketChannel channel, ByteBuffer buffer) {
        try {
            channel.shutdownOutput();
            long deadline = System.nanoTime() + TIME.toNanos();
            long drained = 0;
            boolean peerClosed = false;
            long left = deadline - System.nanoTime();
            while (!peerClosed && drained < MAX_BYTES && left > 0) {
                buffer.clear();
                int n = BoundedReads.readWithTimeout(channel, channel, buffer, Duration.ofNanos(left));
                peerClosed = n == -1; // the client closed its side
                if (!peerClosed) drained += n;
                left = deadline - System.nanoTime();
            }
        } catch (IOException _) {
            // reset by the client, or closed by the watchdog at the deadline
        }
    }
}
