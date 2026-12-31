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

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.http.HttpRequestImpl;

/**
 * The request of a handshake as the handler of a client sees it: the one this side sent. {@link #uri()} is the whole
 * {@code ws} or {@code wss} URI, and {@link #remoteAddress()} the server's address.
 */
record ClientRequest(
        URI uri,
        Headers headers,
        Map<String, String> queryParams,
        InetSocketAddress remoteAddress,
        InetSocketAddress localAddress,
        boolean isSecure)
        implements Request {

    static ClientRequest of(
            URI uri, ClientHandshake handshake, InetSocketAddress remoteAddress, InetSocketAddress localAddress) {
        return new ClientRequest(
                uri,
                handshake.headers(),
                HttpRequestImpl.parseQueryString(uri.getRawQuery()),
                remoteAddress,
                localAddress,
                handshake.origin().secure());
    }

    @Override
    public HttpMethod method() {
        return HttpMethod.GET;
    }

    @Override
    public String path() {
        return uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    }

    @Override
    public String query() {
        return uri.getRawQuery();
    }

    @Override
    public HttpVersion version() {
        return HttpVersion.HTTP_1_1;
    }

    @Override
    public Body body() {
        return Body.empty();
    }

    @Override
    public Map<String, String> pathParams() {
        return Map.of();
    }

    @Override
    public String scheme() {
        return isSecure ? "wss" : "ws";
    }
}
