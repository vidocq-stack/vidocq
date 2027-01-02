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
package io.vidocq.transport.chappe.http;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

import io.vidocq.transport.chappe.api.*;
import io.vidocq.transport.chappe.http.internal.HostSyntax;
import io.vidocq.transport.chappe.http.internal.RequestTargets;

/**
 * Mutable concrete implementation of {@link Request}.
 * <p>
 * Fields are written directly by {@link HttpRequestParser},
 * then the object is exposed read-only to the {@link Handler}.
 * Reusable via {@link #reset()} for keep-alive connections.
 */
public final class HttpRequestImpl implements Request, Headers {

    private static final int INITIAL_HEADER_CAPACITY = 16;

    // --- Fields written by parser or Http2Connection ---
    HttpMethod method;
    String rawUri;
    HttpVersion version;
    String[] headerNames;
    String[] headerValues;
    int headerCount;
    Body body;
    Headers trailers = Headers.empty();

    // --- Public setters for access from io.vidocq.transport.chappe.http.h2 ---
    public void setMethod(HttpMethod method) {
        this.method = method;
    }

    public void setRawUri(String uri) {
        this.rawUri = uri;
    }

    public void setVersion(HttpVersion version) {
        this.version = version;
    }

    public void setBody(Body body) {
        this.body = body;
    }

    public void setTrailers(Headers trailers) {
        this.trailers = trailers != null ? trailers : Headers.empty();
    }

    public int headerCount() {
        return headerCount;
    }

    public String headerName(int i) {
        return headerNames[i];
    }

    public String headerValue(int i) {
        return headerValues[i];
    }

    public void setHeaderCount(int count) {
        this.headerCount = count;
    }

    public void setHeaderName(int i, String name) {
        this.headerNames[i] = name;
    }

    public void setHeaderValue(int i, String value) {
        this.headerValues[i] = value;
    }

    public void setContextPath(String contextPath) {
        this.contextPath = contextPath;
        this.pathInfoCache = null;
    }

    public void setRemoteAddress(java.net.InetSocketAddress remoteAddress) {
        this.remoteAddress = remoteAddress;
    }

    public void setLocalAddress(java.net.InetSocketAddress localAddress) {
        this.localAddress = localAddress;
    }

    public void setSecure(boolean secure) {
        this.secure = secure;
        this.scheme = secure ? "https" : "http";
    }

    /**
     * Sets the connection-level metadata. Called once per connection (HTTP/1.1) or once per
     * stream (HTTP/2); {@link #reset()} keeps it.
     */
    public void initConnectionInfo(ConnectionInfo info) {
        this.remoteAddress = info.remoteAddress();
        this.localAddress = info.localAddress();
        this.tls = info.tls();
        this.connectionId = info.id();
        setSecure(info.secure());
    }

    /**
     * Sets the count of the files the connection and the server hold open, once, when the connection or stream is
     * created; {@link #reset()} keeps it. A request that is given none counts no file.
     */
    public void initOpenFiles(OpenFiles openFiles) {
        this.openFiles = Objects.requireNonNull(openFiles, "openFiles");
    }

    @Override
    public OpenFiles openFiles() {
        return openFiles;
    }

    /** Sets the HTTP/2 stream id, once, when the stream is created; {@link #reset()} keeps it. */
    public void initStreamId(int streamId) {
        this.streamId = streamId;
    }

    // --- Enrichment fields (connection + request) ---
    private String contextPath = "";
    private String pathInfoCache;
    private final java.util.LinkedHashMap<String, Object> attributes = new java.util.LinkedHashMap<>();
    private java.net.InetSocketAddress remoteAddress;
    private java.net.InetSocketAddress localAddress;
    private boolean secure;
    private TlsInfo tls;
    private long connectionId;
    private OpenFiles openFiles = OpenFiles.unlimited();
    private int streamId; // 0 = unset (HTTP/1.1)
    private String scheme = "http";

    // --- Lazily computed fields ---
    private URI uri;
    private String path;
    private String query;
    private boolean pathQueryParsed;
    private Map<String, String> queryParams;
    private Map<String, String> pathParams = Collections.emptyMap();

    public HttpRequestImpl() {
        this.headerNames = new String[INITIAL_HEADER_CAPACITY];
        this.headerValues = new String[INITIAL_HEADER_CAPACITY];
        this.body = Body.empty();
    }

    // --- Written by parser ---

    public void addHeader(String name, String value) {
        if (headerCount == headerNames.length) {
            grow();
        }
        headerNames[headerCount] = name;
        headerValues[headerCount] = value;
        headerCount++;
    }

    /** Injected by the router after matching. */
    public void setPathParams(Map<String, String> params) {
        this.pathParams = params;
    }

    /** Resets for reuse on the same connection. */
    void reset() {
        method = null;
        rawUri = null;
        version = null;
        headerCount = 0;
        body = Body.empty();
        trailers = Headers.empty();
        uri = null;
        path = null;
        query = null;
        pathQueryParsed = false;
        queryParams = null;
        pathParams = Collections.emptyMap();
        // Per-request fields (NOT connection-level: remoteAddress, localAddress, secure, scheme, tls,
        // connectionId, streamId)
        contextPath = "";
        pathInfoCache = null;
        attributes.clear();
    }

    // --- Request interface ---

    @Override
    public HttpMethod method() {
        return method;
    }

    @Override
    public URI uri() {
        if (uri == null) {
            uri = buildUri();
        }
        return uri;
    }

    /**
     * The URI of the request (RFC 9112 §3.3). Its authority comes from an absolute-form target, an authority-form
     * target or the {@code Host} header, never from the path: a {@code //admin/public} target is a path, whether a
     * host comes with it or not. The connections refuse a {@code Host} that is not {@code host[:port]} and a target of
     * no form or with a {@code #} (BUG-20261205-86); a request filled by other means still gets neither an authority,
     * a scheme nor a fragment out of them.
     */
    private URI buildUri() {
        if (rawUri == null) return URI.create("/");
        // Absolute-form (a proxy's request): the target names its own authority (RFC 9112 §3.2.2), and its path is
        // path(), "/" when it has none (BUG-20261209-119).
        String absoluteAuthority = RequestTargets.absoluteFormAuthority(rawUri);
        if (absoluteAuthority != null) {
            // "http://" or "https://", in lower case
            String schemeAndSlashes =
                    rawUri.substring(0, rawUri.indexOf(':') + 3).toLowerCase(Locale.ROOT);
            return URI.create(schemeAndSlashes + absoluteAuthority + RequestTargets.absoluteFormPathAndQuery(rawUri));
        }
        String host = firstOrNull("Host");
        String authority = host != null && !host.isEmpty() && HostSyntax.isHost(host) ? host : null;
        // Asterisk-form: the server itself. Authority-form: the authority alone.
        if (method == HttpMethod.OPTIONS && "*".equals(rawUri)) {
            return URI.create(authority == null ? "*" : scheme + "://" + authority);
        }
        if (method == HttpMethod.CONNECT && RequestTargets.isAuthorityForm(rawUri)) {
            return URI.create(scheme + "://" + rawUri);
        }
        // Origin-form or HTTP/2 :path: a path and a query only. Without an authority, an empty one keeps a path that
        // starts with "//" from being read as one.
        String target = originFormPath(rawUri).replace("#", "%23");
        if (authority != null) return URI.create(scheme + "://" + authority + target);
        return URI.create(target.startsWith("//") ? "//" + target : target);
    }

    /** The absolute path of an origin-form request-target, {@code /} when it is empty. */
    private static String originFormPath(String rawUri) {
        if (rawUri.isEmpty()) return "/";
        if (rawUri.charAt(0) == '/') return rawUri;
        return '/' + rawUri;
    }

    @Override
    public String path() {
        ensurePathQueryParsed();
        return path;
    }

    @Override
    public String query() {
        ensurePathQueryParsed();
        return query;
    }

    @Override
    public HttpVersion version() {
        return version;
    }

    @Override
    public Headers headers() {
        return this;
    }

    // --- Headers interface implementation (avoids ArrayHeaders allocation) ---

    @Override
    public Optional<String> first(String name) {
        var v = firstOrNull(name);
        return v != null ? Optional.of(v) : Optional.empty();
    }

    @Override
    public String firstOrNull(String name) {
        for (int i = 0; i < headerCount; i++) {
            if (headerNames[i] != null && headerNames[i].equalsIgnoreCase(name)) {
                return headerValues[i];
            }
        }
        return null;
    }

    @Override
    public java.util.List<String> all(String name) {
        var result = new java.util.ArrayList<String>();
        for (int i = 0; i < headerCount; i++) {
            if (headerNames[i] != null && headerNames[i].equalsIgnoreCase(name)) {
                result.add(headerValues[i]);
            }
        }
        return java.util.Collections.unmodifiableList(result);
    }

    @Override
    public boolean contains(String name) {
        for (int i = 0; i < headerCount; i++) {
            if (headerNames[i] != null && headerNames[i].equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int size() {
        return headerCount;
    }

    @Override
    public java.util.Iterator<Entry> iterator() {
        return new java.util.Iterator<>() {
            private int index = 0;

            @Override
            public boolean hasNext() {
                return index < headerCount;
            }

            @Override
            public Entry next() {
                if (index >= headerCount) throw new java.util.NoSuchElementException();
                var entry = new Entry(headerNames[index], headerValues[index]);
                index++;
                return entry;
            }
        };
    }

    @Override
    public Body body() {
        return body;
    }

    @Override
    public Headers trailers() {
        return trailers;
    }

    @Override
    public Map<String, String> pathParams() {
        return pathParams;
    }

    @Override
    public Map<String, String> queryParams() {
        if (queryParams == null) {
            queryParams = parseQueryString(query());
        }
        return queryParams;
    }

    @Override
    public String contextPath() {
        return contextPath;
    }

    @Override
    public String pathInfo() {
        if (pathInfoCache == null) {
            var p = path();
            if (contextPath.isEmpty() || !p.startsWith(contextPath)) {
                pathInfoCache = p;
            } else {
                var info = p.substring(contextPath.length());
                pathInfoCache = info.isEmpty() ? "/" : info;
            }
        }
        return pathInfoCache;
    }

    @Override
    public Object attribute(String key) {
        return attributes.get(key);
    }

    @Override
    public Request attribute(String key, Object value) {
        if (value == null) {
            attributes.remove(key);
        } else {
            attributes.put(key, value);
        }
        return this;
    }

    /** Connection-provided hook arming the client-disconnect probe (may be null). */
    @FunctionalInterface
    public interface DisconnectArmer {
        boolean arm(Runnable callback);
    }

    private DisconnectArmer disconnectArmer;

    /** Installed once per connection by {@code HttpConnection}. */
    public void disconnectArmer(DisconnectArmer armer) {
        this.disconnectArmer = armer;
    }

    @Override
    public boolean onDisconnect(Runnable callback) {
        var armer = this.disconnectArmer;
        return armer != null && callback != null && armer.arm(callback);
    }

    @Override
    public java.net.InetSocketAddress remoteAddress() {
        return remoteAddress;
    }

    @Override
    public java.net.InetSocketAddress localAddress() {
        return localAddress;
    }

    @Override
    public boolean isSecure() {
        return secure;
    }

    @Override
    public String scheme() {
        return scheme;
    }

    @Override
    public Optional<TlsInfo> tls() {
        return Optional.ofNullable(tls);
    }

    @Override
    public OptionalLong connectionId() {
        return connectionId > 0 ? OptionalLong.of(connectionId) : OptionalLong.empty();
    }

    @Override
    public OptionalInt streamId() {
        return streamId > 0 ? OptionalInt.of(streamId) : OptionalInt.empty();
    }

    // --- Private helpers ---

    private void ensurePathQueryParsed() {
        if (pathQueryParsed) return;
        pathQueryParsed = true;
        if (rawUri == null) {
            path = "/";
            query = null;
            return;
        }
        String target = pathAndQuery();
        int qIdx = target.indexOf('?');
        if (qIdx == -1) {
            path = target;
            query = null;
        } else {
            path = target.substring(0, qIdx);
            query = target.substring(qIdx + 1);
        }
    }

    /**
     * The path and query of the request target: the target itself, but for an absolute-form, whose path and query
     * follow its authority (RFC 9112 §3.2.2). {@code path()} used to be the whole absolute URI ({@code http://x/public}),
     * which only a catch-all route matched while the path of {@code uri()} was {@code /public} (BUG-20261209-119).
     */
    private String pathAndQuery() {
        if (!RequestTargets.isAbsoluteForm(rawUri)) return rawUri;
        String absolute = RequestTargets.absoluteFormPathAndQuery(rawUri);
        return absolute != null ? absolute : rawUri;
    }

    public static Map<String, String> parseQueryString(String qs) {
        if (qs == null || qs.isEmpty()) {
            return Collections.emptyMap();
        }
        var map = new LinkedHashMap<String, String>();
        int start = 0;
        while (start <= qs.length()) {
            int ampIdx = qs.indexOf('&', start);
            if (ampIdx == -1) ampIdx = qs.length();
            var pair = qs.substring(start, ampIdx);
            int eqIdx = pair.indexOf('=');
            if (eqIdx > 0) {
                map.put(formDecode(pair.substring(0, eqIdx)), formDecode(pair.substring(eqIdx + 1)));
            } else if (!pair.isEmpty()) {
                map.put(formDecode(pair), "");
            }
            start = ampIdx + 1;
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * {@code s} decoded as the WHATWG URL Standard decodes {@code application/x-www-form-urlencoded}: {@code +} is a
     * space, {@code %} and two hex digits a byte, the bytes read as UTF-8 (U+FFFD for a byte that is not), and a
     * {@code %} that does not start such an escape ({@code %zz}, {@code %4}) stays as it is. {@code URLDecoder} threw
     * on that malformed escape, and a handler that read the query was answered 500 (BUG-20261216-13).
     */
    private static String formDecode(String s) {
        int pct = s.indexOf('%');
        if (pct < 0) return s.indexOf('+') < 0 ? s : s.replace('+', ' ');
        int len = s.length();
        var out = new StringBuilder(len);
        out.append(s.substring(0, pct).replace('+', ' '));
        byte[] bytes = new byte[(len - pct) / 3 + 1];
        int pending = 0;
        int i = pct;
        while (i < len) {
            int b = escapedByte(s, i);
            if (b >= 0) {
                bytes[pending++] = (byte) b;
                i += 3;
            } else {
                flush(out, bytes, pending);
                pending = 0;
                char c = s.charAt(i++);
                out.append(c == '+' ? ' ' : c);
            }
        }
        flush(out, bytes, pending);
        return out.toString();
    }

    /** The byte of the escape at {@code i} ({@code %} and two hex digits), or -1 when none starts there. */
    private static int escapedByte(String s, int i) {
        if (s.charAt(i) != '%' || i + 2 >= s.length()) return -1;
        int high = hexValue(s.charAt(i + 1));
        int low = hexValue(s.charAt(i + 2));
        return high < 0 || low < 0 ? -1 : (high << 4) | low;
    }

    /** The value of an ASCII hex digit, or -1: {@code Character.digit} would take other scripts' digits too. */
    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    /** Appends the first {@code pending} decoded bytes of {@code bytes} as UTF-8 to {@code out}. */
    private static void flush(StringBuilder out, byte[] bytes, int pending) {
        if (pending > 0) out.append(new String(bytes, 0, pending, StandardCharsets.UTF_8));
    }

    private void grow() {
        int newLen = headerNames.length * 2;
        var newNames = new String[newLen];
        var newValues = new String[newLen];
        System.arraycopy(headerNames, 0, newNames, 0, headerCount);
        System.arraycopy(headerValues, 0, newValues, 0, headerCount);
        headerNames = newNames;
        headerValues = newValues;
    }
}
