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
package io.vidocq.transport.chappe.api.settings;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Optional;

import io.vidocq.transport.chappe.api.ForwardingRequest;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;

/**
 * A request of a listener that trusts proxies, as the handlers see it ({@link ForwardedRequests}).
 *
 * <p>{@link #tls()}, {@link #localAddress()} and {@link #connectionId()} still describe the connection of the last
 * hop: {@link #isSecure()} may be {@code true} without a TLS session, when a trusted proxy ended TLS.
 */
final class ProxiedRequest implements ForwardingRequest {

    private static final String HOST = "Host";

    private final Request delegate;
    private final InetSocketAddress remoteAddress;
    private final String scheme;
    private final Headers headers;
    private final boolean forwarded;
    /** {@link #uri()}, built when first asked: not every stack reads it. */
    private URI uri;

    /**
     * @param delegate      the request as the listener received it
     * @param remoteAddress the client, or the last hop that could be named
     * @param scheme        {@code http} or {@code https}: the scheme the client used
     * @param headers       the headers, whose {@code Host} is the host the client asked for
     * @param forwarded     whether a trusted proxy sent the request; {@code false} for a request of any other
     *                      peer, whose forwarding headers were removed
     */
    ProxiedRequest(
            Request delegate, InetSocketAddress remoteAddress, String scheme, Headers headers, boolean forwarded) {
        this.delegate = delegate;
        this.remoteAddress = remoteAddress;
        this.scheme = scheme;
        this.headers = headers;
        this.forwarded = forwarded;
    }

    @Override
    public Request delegate() {
        return delegate;
    }

    /** Whether a trusted proxy sent the request. */
    boolean forwarded() {
        return forwarded;
    }

    @Override
    public InetSocketAddress remoteAddress() {
        return remoteAddress;
    }

    @Override
    public String scheme() {
        return scheme;
    }

    @Override
    public boolean isSecure() {
        return "https".equals(scheme);
    }

    @Override
    public Headers headers() {
        return headers;
    }

    @Override
    public Optional<String> header(String name) {
        return headers.first(name);
    }

    /**
     * The URI of the request with the scheme and the host the client used, when the listener built it from the
     * {@code Host} header it received; the URI of an absolute request target as it came.
     */
    @Override
    public URI uri() {
        URI built = uri;
        if (built == null) {
            built = forwardedUri();
            uri = built;
        }
        return built;
    }

    private URI forwardedUri() {
        URI received = delegate.uri();
        String host = headers.firstOrNull(HOST);
        String receivedHost = delegate.headers().firstOrNull(HOST);
        if (!forwarded
                || received == null
                || host == null
                || received.getRawAuthority() == null
                || !received.getRawAuthority().equalsIgnoreCase(receivedHost)) {
            return received;
        }
        String path = received.getRawPath() == null ? "" : received.getRawPath();
        String query = received.getRawQuery() == null ? "" : "?" + received.getRawQuery();
        try {
            return URI.create(scheme + "://" + host + path + query);
        } catch (IllegalArgumentException _) {
            return received;
        }
    }
}
