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

import java.net.URI;
import java.util.Locale;

/**
 * Where a client connects: what a {@code ws} or {@code wss} URI says of it, and nothing else. It is also what a message
 * or a log line names, never the user info, the path nor the query, where a token often travels.
 *
 * @param host the host as the URI writes it, an IPv6 literal without its brackets
 * @param port the port, the default one of the scheme when the URI has none
 */
record ClientOrigin(boolean secure, String host, int port) {

    private static final int WS_PORT = 80;
    private static final int WSS_PORT = 443;

    /** @throws IllegalArgumentException if a client cannot connect to {@code uri}; the message does not quote it */
    static ClientOrigin of(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean secure = scheme.equals("wss");
        if (!secure && !scheme.equals("ws")) {
            throw new IllegalArgumentException("The scheme of a WebSocket URI is ws or wss");
        }
        String host = uri.getHost();
        if (host == null) throw new IllegalArgumentException("A WebSocket URI names a host");
        if (uri.getRawFragment() != null) {
            throw new IllegalArgumentException("A WebSocket URI has no fragment (RFC 6455 §3)");
        }
        int defaultPort = secure ? WSS_PORT : WS_PORT;
        int port = uri.getPort() < 0 ? defaultPort : uri.getPort();
        if (port == 0 || port > 0xFFFF) throw new IllegalArgumentException("The port of a WebSocket URI is 1 to 65535");
        String name = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        return new ClientOrigin(secure, name, port);
    }

    /** The {@code Host} of the request: the port only when it is not the default one (RFC 6455 §4.1). */
    String hostHeader() {
        int defaultPort = secure ? WSS_PORT : WS_PORT;
        return port == defaultPort ? bracketed() : authority();
    }

    /** {@code host:port}. */
    String authority() {
        return bracketed() + ":" + port;
    }

    private String bracketed() {
        return host.indexOf(':') >= 0 ? "[" + host + "]" : host;
    }

    @Override
    public String toString() {
        return (secure ? "wss://" : "ws://") + authority();
    }
}
