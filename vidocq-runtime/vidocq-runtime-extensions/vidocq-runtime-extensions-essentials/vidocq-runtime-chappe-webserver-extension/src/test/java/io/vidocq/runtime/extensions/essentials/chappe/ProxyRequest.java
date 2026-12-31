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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;

/**
 * A request as a listener receives it, for the tests of the trusted proxies: {@code GET /path} from a peer, over
 * plain HTTP or TLS, with headers.
 *
 * @param peer    the address of the socket's other end
 * @param secure  whether the connection is TLS
 * @param headers the headers received
 */
record ProxyRequest(InetSocketAddress peer, boolean secure, Headers headers) implements Request {

    /** A plain request from {@code peer}, port 40000, with {@code headers} as name and value pairs. */
    static ProxyRequest from(String peer, String... headers) {
        return of(peer, false, headers);
    }

    /** A request from {@code peer}, port 40000, with {@code headers} as name and value pairs. */
    static ProxyRequest of(String peer, boolean secure, String... headers) {
        Headers.Builder builder = Headers.builder();
        for (int i = 0; i < headers.length; i += 2) {
            builder.add(headers[i], headers[i + 1]);
        }
        return new ProxyRequest(new InetSocketAddress(InetAddress.ofLiteral(peer), 40_000), secure, builder.build());
    }

    @Override
    public HttpMethod method() {
        return HttpMethod.GET;
    }

    /** As Chappe builds it: from the scheme of the connection and the {@code Host} header, when there is one. */
    @Override
    public URI uri() {
        String host = headers.firstOrNull("Host");
        return URI.create(host == null ? path() + "?a=1%2F2" : scheme() + "://" + host + path() + "?a=1%2F2");
    }

    @Override
    public String path() {
        return "/path";
    }

    @Override
    public String query() {
        return "a=1%2F2";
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
    public Map<String, String> queryParams() {
        return Map.of();
    }

    @Override
    public InetSocketAddress remoteAddress() {
        return peer;
    }

    @Override
    public boolean isSecure() {
        return secure;
    }
}
