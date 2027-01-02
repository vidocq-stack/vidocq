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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpExchange;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A {@link CassiniHttpExchange} held entirely in memory: the request is given up
 * front, the response is collected for assertions. Lets a test drive
 * {@code DefaultCassiniHttpAdapter.dispatch} end to end without opening a socket.
 */
public final class InMemoryExchange implements CassiniHttpExchange {

    private final String method;
    private final URI uri;
    private final Map<String, List<String>> requestHeaders = new LinkedHashMap<>();
    private final byte[] body;
    private final Map<String, Object> attributes = new HashMap<>();
    private final Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
    private final ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
    private int status = -1;

    private InMemoryExchange(String method, String path, String contentType, byte[] body) {
        this(method, "127.0.0.1", path, contentType, body);
    }

    private InMemoryExchange(String method, String authority, String path, String contentType, byte[] body) {
        this.method = method;
        this.uri = URI.create("http://" + authority + path);
        this.body = body;
        if (contentType != null) requestHeaders.put("Content-Type", List.of(contentType));
        requestHeaders.put("Content-Length", List.of(String.valueOf(body == null ? 0 : body.length)));
    }

    /** A {@code POST} with the given {@code Content-Type} and UTF-8 body ({@code ""} = empty body). */
    static InMemoryExchange post(String path, String contentType, String body) {
        return new InMemoryExchange("POST", path, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    /** A {@code PUT} with the given {@code Content-Type} and UTF-8 body. */
    static InMemoryExchange put(String path, String contentType, String body) {
        return new InMemoryExchange("PUT", path, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    /** A {@code GET} with no body. */
    public static InMemoryExchange get(String path) {
        return new InMemoryExchange("GET", path, null, null);
    }

    /** A {@code GET} with no body, addressed to {@code authority} ({@code host[:port]}). */
    static InMemoryExchange get(String authority, String path) {
        return new InMemoryExchange("GET", authority, path, null, null);
    }

    /** Any method, with an optional {@code Content-Type} and UTF-8 body ({@code null} = no body). */
    public static InMemoryExchange request(String method, String path, String contentType, String body) {
        return new InMemoryExchange(method, path, contentType,
                body == null ? null : body.getBytes(StandardCharsets.UTF_8));
    }

    /** Adds a request header value. */
    public InMemoryExchange header(String name, String value) {
        requestHeaders.computeIfAbsent(name, _ -> new java.util.ArrayList<>()).add(value);
        return this;
    }

    /** Replaces every value of a request header; null removes it. */
    public InMemoryExchange replaceHeader(String name, String value) {
        if (value == null) requestHeaders.remove(name);
        else requestHeaders.put(name, new java.util.ArrayList<>(List.of(value)));
        return this;
    }

    private String contextPath = "";
    private boolean failingBody;
    private String failure = "connection reset";

    /** Serves the request under an application prefix (e.g. {@code /app}). */
    public InMemoryExchange contextPath(String prefix) {
        this.contextPath = prefix;
        return this;
    }

    /** A request whose body fails on the first read, as a connection cut mid-body does. */
    InMemoryExchange failingBody() {
        this.failingBody = true;
        return this;
    }

    /** A request whose body fails on the first read with {@code message}, as a transport that quotes what it read does. */
    InMemoryExchange failingBody(String message) {
        this.failingBody = true;
        this.failure = message;
        return this;
    }

    @Override public String contextPath() { return contextPath; }

    /** The path the transport routes the request on, when a test gives one apart from the request URI. */
    private String routedPath;

    /**
     * Routes the request on {@code path}, as a transport whose routing path is not the path of the request URI does:
     * Chappe routes {@code OPTIONS *} on {@code *} while its URI has an empty path, and a mount that strips its prefix
     * hands the path without its trailing {@code /}.
     */
    InMemoryExchange routedOn(String path) {
        this.routedPath = path;
        return this;
    }

    /** As the transports do (Chappe's pathInfo): routing does not ask for the request URI. */
    @Override public String routingPath() {
        if (routedPath != null) return routedPath;
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) return "/";
        if (!contextPath.isEmpty() && !"/".equals(contextPath) && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return path.isEmpty() ? "/" : path;
    }

    /** The first value of a response header, or null. */
    String responseHeader(String name) {
        for (var e : responseHeaders.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) return e.getValue().get(0);
        }
        return null;
    }

    int status() { return status; }

    String responseText() { return responseBody.toString(StandardCharsets.UTF_8); }

    String responseContentType() {
        List<String> v = responseHeaders.get("Content-Type");
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    @Override public String method() { return method; }
    /** How many times the dispatch asked for the request URI. */
    int requestUriCalls;

    @Override public URI requestUri() {
        requestUriCalls++;
        // As Chappe's Request.uri() does for a target holding '|', '{' or a bad '%' escape: URI.create throws
        if (unparsableTarget != null) return URI.create(unparsableTarget);
        return uri;
    }

    /** A raw target that is no URI, which {@link #requestUri()} fails to parse; routing still sees the path. */
    private String unparsableTarget;

    /** Gives a raw request target that is no URI, e.g. {@code /q?x=%zz}: {@link #requestUri()} throws, as Chappe's. */
    InMemoryExchange unparsableTarget(String target) {
        this.unparsableTarget = target;
        this.rawTarget = target;
        return this;
    }
    /** The raw request target, when a test sets one; the request URI otherwise. */
    private String rawTarget;

    /** Gives the raw request target, e.g. an origin-form one ({@code /path}). */
    InMemoryExchange rawTarget(String target) {
        this.rawTarget = target;
        return this;
    }

    /** Whether this exchange stands for a transport that bounds the request body by itself, as Chappe. */
    private boolean transportBoundsBody;

    /** Stands for a transport that bounds the request body by itself, as Chappe does with its maxRequestSize. */
    InMemoryExchange transportBoundsBody() {
        this.transportBoundsBody = true;
        return this;
    }

    @Override public boolean boundsRequestBody() { return transportBoundsBody; }

    /** What the dispatch asked to run when the client goes away, or null. */
    private volatile Runnable onDisconnect;

    @Override public boolean onClientDisconnect(Runnable callback) {
        this.onDisconnect = callback;
        return true;
    }

    /** Whether the dispatch asked to hear that the client goes away. */
    boolean watchesDisconnect() { return onDisconnect != null; }

    /** The client goes away: runs what the dispatch asked to run then. */
    void disconnect() {
        Runnable callback = onDisconnect;
        if (callback != null) callback.run();
    }

    @Override public String requestUriRaw() { return rawTarget != null ? rawTarget : uri.toString(); }
    @Override public Map<String, List<String>> requestHeaders() { return requestHeaders; }
    @Override public InputStream requestBody() {
        if (failingBody) {
            return new InputStream() {
                @Override public int read() throws java.io.IOException {
                    throw new java.io.IOException(failure);
                }
                @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
                    throw new java.io.IOException(failure);
                }
            };
        }
        if (body == null) return null;
        InputStream stream = new ByteArrayInputStream(body);
        handedOutBodies.add(stream);
        return stream;
    }

    /** Every stream {@link #requestBody()} handed out, to tell a stream of the transport from a copy of its bytes. */
    final List<InputStream> handedOutBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
    @Override public void setStatus(int code) { this.status = code; }
    @Override public Map<String, List<String>> responseHeaders() { return responseHeaders; }
    @Override public OutputStream responseBody() { return responseBody; }

    /** How many times the dispatch handed the whole response body at once. */
    int wholeBodyWrites;

    @Override public void writeResponseBody(byte[] body) throws java.io.IOException {
        wholeBodyWrites++;
        responseBody.write(body);
    }

    /** The array of the last body handed over with a length, kept to check it was not copied. */
    byte[] handedOverArray;

    @Override public void writeResponseBody(byte[] body, int offset, int length) throws java.io.IOException {
        wholeBodyWrites++;
        handedOverArray = body;
        responseBody.write(body, offset, length);
    }

    /** The header map the dispatch handed over, or null when it copied its headers one by one. */
    Map<String, List<String>> handedOverHeaders;

    @Override public void putResponseHeaders(Map<String, List<String>> headers) {
        handedOverHeaders = headers;
        responseHeaders.putAll(headers);
    }
    private SocketAddress remote;

    /** The client address the request comes from, as a transport gives it; none by default. */
    InMemoryExchange from(String address) {
        this.remote = new java.net.InetSocketAddress(java.net.InetAddress.ofLiteral(address), 50_000);
        return this;
    }

    @Override public SocketAddress remoteAddress() { return remote; }
    @Override public boolean isSecure() { return false; }
    private String scheme;
    private Principal principal;
    private java.util.Set<String> roles = java.util.Set.of();

    /** The caller the transport (a Servlet container, say) authenticated, as {@code userPrincipal()} and company answer. */
    public InMemoryExchange authenticatedBy(String authScheme, Principal caller, java.util.Set<String> callerRoles) {
        this.scheme = authScheme;
        this.principal = caller;
        this.roles = callerRoles;
        return this;
    }

    @Override public String authScheme() { return scheme; }
    @Override public Principal userPrincipal() { return principal; }
    @Override public boolean isUserInRole(String role) { return roles.contains(role); }
    @Override public void setAttribute(String key, Object value) { attributes.put(key, value); }
    @Override public Object getAttribute(String key) { return attributes.get(key); }
}
