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
 * What a servlet request reads once its exchange ended without a copy of chappe's request
 * ({@link RequestCopy} failed, or the request opened no async cycle and its response was completed):
 * every read throws {@link IllegalStateException}, so a thread that outlives the request fails
 * cleanly instead of reading the request chappe recycled for the next one of the connection
 * (BUG-20261205-87, BUG-20261216-03).
 */
final class EndedRequest implements Request {

    static final Request INSTANCE = new EndedRequest();

    private EndedRequest() {
    }

    private static IllegalStateException ended() {
        return new IllegalStateException("the request ended: its exchange is over");
    }

    @Override public HttpMethod method() { throw ended(); }
    @Override public URI uri() { throw ended(); }
    @Override public String path() { throw ended(); }
    @Override public String query() { throw ended(); }
    @Override public HttpVersion version() { throw ended(); }
    @Override public Headers headers() { throw ended(); }
    @Override public Body body() { throw ended(); }
    @Override public Headers trailers() { throw ended(); }
    @Override public Optional<String> header(String name) { throw ended(); }
    @Override public Map<String, String> pathParams() { throw ended(); }
    @Override public Map<String, String> queryParams() { throw ended(); }
    @Override public String contextPath() { throw ended(); }
    @Override public String pathInfo() { throw ended(); }
    @Override public Object attribute(String key) { throw ended(); }
    @Override public Request attribute(String key, Object value) { throw ended(); }
    @Override public boolean onDisconnect(Runnable callback) { throw ended(); }
    @Override public InetSocketAddress remoteAddress() { throw ended(); }
    @Override public InetSocketAddress localAddress() { throw ended(); }
    @Override public boolean isSecure() { throw ended(); }
    @Override public String scheme() { throw ended(); }
    @Override public Optional<TlsInfo> tls() { throw ended(); }
    @Override public OptionalLong connectionId() { throw ended(); }
    @Override public OptionalInt streamId() { throw ended(); }
}
