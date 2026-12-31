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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.TlsInfo;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * What {@link HttpServletRequestImpl} reads of a chappe {@link Request}, copied while that request is
 * still the client's: chappe recycles its HTTP/1.x request object for the next request of the
 * connection, so a thread of the application that outlives the exchange reads this copy instead
 * (BUG-20261205-87). The body is the exchange's own: chappe detaches it once the exchange ended, so a
 * read of it then fails (chappe's BUG-20261205-105).
 *
 * <p>{@link #uri()} and {@link #queryParams()} are not kept: the servlet request reads neither, and
 * parsing them only for a copy would cost each copy a URI.</p>
 */
final class RequestCopy implements Request {

    private final HttpMethod method;
    private final String path;
    private final String query;
    private final HttpVersion version;
    private final Headers headers;
    private final Headers trailers;
    private final Body body;
    private final Map<String, String> pathParams;
    private final String contextPath;
    private final String pathInfo;
    private final InetSocketAddress remoteAddress;
    private final InetSocketAddress localAddress;
    private final boolean secure;
    private final String scheme;
    private final Optional<TlsInfo> tls;
    private final OptionalLong connectionId;
    private final OptionalInt streamId;

    private RequestCopy(Request request) {
        method = request.method();
        path = request.path();
        query = request.query();
        version = request.version();
        Headers.Builder copied = Headers.builder();
        for (Headers.Entry e : request.headers()) copied.add(e.name(), e.value());
        headers = copied.build();
        trailers = request.trailers(); // set once, never recycled: chappe swaps the whole object
        body = request.body();
        pathParams = Map.copyOf(request.pathParams());
        contextPath = request.contextPath();
        pathInfo = request.pathInfo();
        remoteAddress = request.remoteAddress();
        localAddress = request.localAddress();
        secure = request.isSecure();
        scheme = request.scheme();
        tls = request.tls();
        connectionId = request.connectionId();
        streamId = request.streamId();
    }

    /** A copy of {@code request}, taken while it is still the client's. */
    static Request of(Request request) {
        return new RequestCopy(request);
    }

    @Override public HttpMethod method() { return method; }

    @Override
    public URI uri() {
        throw new IllegalStateException("the URI of a request is not kept once its exchange ended");
    }

    @Override public String path() { return path; }
    @Override public String query() { return query; }
    @Override public HttpVersion version() { return version; }
    @Override public Headers headers() { return headers; }
    @Override public Body body() { return body; }
    @Override public Headers trailers() { return trailers; }
    @Override public Map<String, String> pathParams() { return pathParams; }

    @Override
    public Map<String, String> queryParams() {
        throw new IllegalStateException("the query parameters of a request are not kept once its exchange ended");
    }

    @Override public String contextPath() { return contextPath; }
    @Override public String pathInfo() { return pathInfo; }
    @Override public InetSocketAddress remoteAddress() { return remoteAddress; }
    @Override public InetSocketAddress localAddress() { return localAddress; }
    @Override public boolean isSecure() { return secure; }
    @Override public String scheme() { return scheme; }
    @Override public Optional<TlsInfo> tls() { return tls; }
    @Override public OptionalLong connectionId() { return connectionId; }
    @Override public OptionalInt streamId() { return streamId; }
}
