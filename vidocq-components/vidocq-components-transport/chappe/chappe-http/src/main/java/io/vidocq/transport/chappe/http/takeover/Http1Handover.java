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
package io.vidocq.transport.chappe.http.takeover;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.ServerConfig;

/**
 * The HTTP/1.1 connection an {@link Http1Takeover} runs on: its channels, bounded as the server's settings say, and
 * the bytes the transport read past the request head.
 */
public interface Http1Handover {

    /** The request that asked for the upgrade, as the route matched it (path parameters included). */
    Request request();

    /** The settings of the server: timeouts, whether its build is exposed. */
    ServerConfig config();

    /** Where the peer's bytes come from, unbounded: read through {@link #readBuffer()}. */
    ReadableByteChannel readChannel();

    /**
     * {@link #readChannel()} with each read, once its first byte arrived, bounded by the server's {@code readTimeout}:
     * past it the connection is closed. {@code what} names it in the failure. The bound ends when
     * {@link Http1Takeover#takeOver} returns.
     */
    ReadableByteChannel boundedReadChannel(String what);

    /** The buffer the transport reads the connection through, in read mode, holding the bytes past the head. */
    ByteBuffer readBuffer();

    /** Where this side's bytes go, each write bounded by the server's {@code writeTimeout}. */
    WritableByteChannel writeChannel();

    /** Closes the connection gracefully (over TLS: with its close_notify). */
    Closeable closeable();

    /** Closes the connection at once, sending nothing and waiting for no write. */
    Closeable abortCloseable();

    /**
     * Bounds the wait for the peer's next bytes by the server's {@code readTimeout}: past it the connection is closed.
     * For a closing handshake, after this side sent its close.
     */
    void boundNextRead();
}
