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
package io.vidocq.transport.chappe.api;

import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * HTTP request — read-only view exposed to {@link Handler handlers}.
 * <p>
 * Implementations (in {@code chappe-http}) may reuse and recycle instances
 * to minimise allocations.
 */
public interface Request {

    /** HTTP method (GET, POST, …). */
    HttpMethod method();

    /** Full request URI. */
    URI uri();

    /**
     * Request path (without query string), raw, as the router matches it. For an absolute-form target
     * ({@code GET http://host/a?b}, RFC 9112 §3.2.2), the path of that URI ({@code /a}), {@code /} when it has none.
     */
    String path();

    /** Raw query string, or {@code null} if absent. */
    String query();

    /** HTTP protocol version. */
    HttpVersion version();

    /** Request headers. */
    Headers headers();

    /** Request body. */
    Body body();

    /**
     * HTTP trailers sent by the client after the body (HTTP/2 §8.1, chunked HTTP/1.1 §7.1.2).
     * <p>
     * Empty by default. In HTTP/2, trailers arrive in a second HEADERS frame
     * after the DATA frames. Call only <b>after</b> fully reading
     * {@link #body()}, otherwise may return {@link Headers#empty()}.
     */
    default Headers trailers() {
        return Headers.empty();
    }

    /** Shortcut: first value of header {@code name}. */
    default Optional<String> header(String name) {
        return headers().first(name);
    }

    /**
     * Path parameters captured by the router (e.g. {@code {id} → "42"}).
     * Empty if the router matched no parameters.
     */
    Map<String, String> pathParams();

    /**
     * Query string parameters.
     * If a key is duplicated, only the last value is kept.
     */
    Map<String, String> queryParams();

    /** Shortcut: value of a query-string parameter. */
    default Optional<String> queryParam(String name) {
        return Optional.ofNullable(queryParams().get(name));
    }

    /** Context path set by mount(), empty string "" by default. */
    default String contextPath() {
        return "";
    }

    /** Path after context stripping. For unmounted handlers, equals path(). */
    default String pathInfo() {
        return path();
    }

    /** Per-request mutable attribute (for Servlet/JAX-RS state sharing). */
    default Object attribute(String key) {
        return null;
    }

    /** Sets a per-request attribute. Returns this for chaining. */
    default Request attribute(String key, Object value) {
        return this;
    }

    /**
     * Registers a callback invoked if the client connection is detected as
     * closed (FIN or RST) while this request is still being handled — i.e.
     * before the handler has returned its {@link Response}. Intended for
     * long-suspended responses (JAX-RS {@code @Suspended AsyncResponse}):
     * the callback lets the application stop working for a client that is
     * gone instead of waiting for its own timeout.
     *
     * <p>Detection is best-effort, via a non-destructive read probe on the
     * connection's parse buffer (pipelined bytes are preserved). The probe is
     * disarmed as soon as the handler returns; once the response is being
     * written, a disconnect surfaces as a write failure instead.
     *
     * <p>It may also be armed from {@link Body#release()} of the response body,
     * on the server's thread: a release that waits for the body's producer
     * (an application still running after its response was written, such as
     * the answer to a {@code HEAD}) learns that the client left. That probe is
     * disarmed once the release returns, before the connection is read again.
     *
     * <p>A half-closed client (FIN) fires the callback too, and may still read:
     * the requests it pipelined before are served once the response is written
     * and its body released, never before. The connection reads nothing into
     * this request while its handler runs or its body's release waits. A
     * release interrupted by the server's stop closes the connection instead.
     *
     * @return {@code true} if the probe was armed; {@code false} when the
     *         transport cannot probe — current limitations: TLS and HTTP/2
     *         connections, and requests whose body has not been fully
     *         consumed (the probe shares the parse buffer).
     */
    default boolean onDisconnect(Runnable callback) {
        return false;
    }

    /** Remote (client) socket address. */
    default java.net.InetSocketAddress remoteAddress() {
        return null;
    }

    /** Local (server) socket address. */
    default java.net.InetSocketAddress localAddress() {
        return null;
    }

    /** True if the connection is TLS-secured. */
    default boolean isSecure() {
        return false;
    }

    /**
     * The count of the files the server holds open at once, that a handler takes a place in when it opens a file for
     * its response ({@link OpenFile#open}): the places of this request's connection and of the server, both. Without
     * a limit ({@link OpenFiles#unlimited()}) by default, for a request no server counts.
     */
    default OpenFiles openFiles() {
        return OpenFiles.unlimited();
    }

    /** URI scheme: "http" or "https". */
    default String scheme() {
        return isSecure() ? "https" : "http";
    }

    /**
     * The TLS session of the connection that carried this request, or empty on a cleartext
     * connection. Present exactly when {@link #isSecure()} is {@code true}.
     *
     * <p>Read once per connection, when the TLS handshake completes, and shared by every
     * request of that connection (HTTP/1.1 keep-alive, HTTP/2 streams).
     * {@link TlsInfo#peerCertificates()} holds the client's chain when the listener asked for
     * one (see {@link Server.Builder#tls(javax.net.ssl.SSLContext, ClientAuth)}) and the client
     * sent it.
     */
    default Optional<TlsInfo> tls() {
        return Optional.empty();
    }

    /**
     * An identifier of the connection that carried this request, positive and unique for the JVM
     * lifetime, and stable for the connection's lifetime: every HTTP/1.1 keep-alive request and
     * every HTTP/2 stream of one connection reports the same value. Empty when the request
     * does not come from a server connection.
     */
    default OptionalLong connectionId() {
        return OptionalLong.empty();
    }

    /**
     * The HTTP/2 stream identifier of this request (odd and positive for a client-initiated
     * stream), or empty over HTTP/1.1.
     */
    default OptionalInt streamId() {
        return OptionalInt.empty();
    }
}
