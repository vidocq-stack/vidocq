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

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.jakartaee.foy.internal.container.ContextLoaderScope;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.error.ControlCharacters;
import io.vidocq.jakartaee.foy.internal.http.BoundedInputStream;
import io.vidocq.jakartaee.foy.internal.http.CookieCodec;
import io.vidocq.jakartaee.foy.internal.http.MalformedMultipartException;
import io.vidocq.jakartaee.foy.internal.http.MultipartLimitException;
import io.vidocq.jakartaee.foy.internal.http.MultipartParser;
import io.vidocq.jakartaee.foy.internal.http.PartImpl;
import io.vidocq.jakartaee.foy.internal.http.PartStorage;
import io.vidocq.jakartaee.foy.internal.http.RequestLimits;
import io.vidocq.jakartaee.foy.internal.http.TooManyParametersException;
import io.vidocq.jakartaee.foy.internal.security.CredentialCheck;
import io.vidocq.jakartaee.foy.internal.security.SecuritySettings;
import io.vidocq.jakartaee.foy.internal.security.WebSecurity;
import io.vidocq.jakartaee.foy.internal.session.HttpSessionImpl;
import io.vidocq.jakartaee.foy.internal.session.SessionManager;
import io.vidocq.jakartaee.foy.spi.security.Identity;
import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletConnection;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletMapping;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.Part;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Adapts a {@link Request} Chappe into {@link HttpServletRequest} Servlet 6.1.
 *
 * <p>Minimal implementation for the M2a milestone — many methods return
 * {@link UnsupportedOperationException}. They will be expanded upon as milestones progress.
 * (session, async, multipart, security, upgrade, etc.).</p>
 */
public final class HttpServletRequestImpl implements HttpServletRequest {

    /**
     * The request chappe handed over: over HTTP/1.x, chappe recycles it for the next request of the
     * connection. Only the TLS session, read when the request is built and for the peer certificates,
     * is read from it directly: it belongs to the connection, and nothing recycles it. The rest goes
     * through {@link #fromChappe}.
     */
    private final Request chappe;
    private static final System.Logger LOG = System.getLogger(HttpServletRequestImpl.class.getName());
    /**
     * What this request reads: {@link #chappe}, or its copy once the exchange ended
     * ({@link #keepOwnCopy()}). Only read through {@link #fromChappe}.
     */
    private final java.util.concurrent.atomic.AtomicReference<Request> source;
    /** Orders the swap to the copy with the reads of {@link #source} (BUG-20261205-87). */
    private final java.util.concurrent.locks.StampedLock sourceSwap = new java.util.concurrent.locks.StampedLock();
    private final String contextPath;
    private final String servletPath;
    private final String pathInfo;
    private final ServletContext servletContext;
    private final SessionManager sessionManager;
    private final Map<String, Object> attributes = new HashMap<>();
    private String characterEncoding;
    private ServletInputStream inputStream;
    private BufferedReader reader;
    private Cookie[] parsedCookies;
    private String requestedSessionId;
    private HttpSessionImpl currentSession;

    public HttpServletRequestImpl(Request chappe, ServletContext ctx,
                                  String contextPath, String servletPath, String pathInfo) {
        this(chappe, ctx, contextPath, servletPath, pathInfo, null);
    }

    public HttpServletRequestImpl(Request chappe, ServletContext ctx,
                                  String contextPath, String servletPath, String pathInfo,
                                  SessionManager sessionManager) {
        this.chappe = chappe;
        this.source = new java.util.concurrent.atomic.AtomicReference<>(chappe);
        this.servletContext = ctx;
        this.contextPath = contextPath;
        this.servletPath = servletPath;
        this.pathInfo = pathInfo;
        this.sessionManager = sessionManager;
        if (chappe != null) chappe.tls().ifPresent(t -> TlsAttributes.seed(t, attributes));
    }

    /** The request chappe handed over, as the handlers in front of the bridge made it; {@code null} in a test. */
    Request chappeRequest() {
        return chappe;
    }

    /**
     * What {@code reader} reads of the request: of chappe's request while the exchange runs, of its copy
     * afterwards. A read that overlapped the swap to the copy is read again from the copy, so it never
     * returns what chappe's recycled request holds then: the next request of the connection. The
     * common case costs three volatile reads and a fence, with no lock taken. {@code reader} must return
     * a value that no longer reads the request (a {@code String}, a copied list), never a view of it.
     */
    private <T> T fromChappe(java.util.function.Function<Request, T> reader) {
        long stamp = sourceSwap.tryOptimisticRead();
        if (stamp != 0L) {
            try {
                T value = reader.apply(source.get());
                if (sourceSwap.validate(stamp)) return value;
            } catch (RuntimeException e) {
                // chappe's request was reset under the read: read the copy instead
                if (sourceSwap.validate(stamp)) throw e;
            }
        }
        long held = sourceSwap.readLock(); // the swap is in progress, or happened during the read
        try {
            return reader.apply(source.get());
        } finally {
            sourceSwap.unlockRead(held);
        }
    }

    /**
     * The exchange ends (the pipeline is done with the request), before chappe may reset its request
     * or parse the next request into it: when a thread of the application may still read this request
     * (it opened an async cycle, so a thread of that cycle or of the application's own may outlive
     * it), the request keeps a copy of what it reads of chappe's from now on (BUG-20261205-87). The
     * copy costs one {@link io.vidocq.transport.chappe.api.Headers} built from the request's headers, once per
     * async request over HTTP/1.x; HTTP/2 hands each stream a request of its own, which nothing
     * recycles. A copy that cannot be taken leaves an {@link EndedRequest} instead, whose reads throw
     * {@link IllegalStateException}: this method never throws, since the pipeline must still settle
     * the head chappe waits on.
     */
    void keepOwnCopy() {
        if (chappe == null || !asyncOpened || chappe.version() == io.vidocq.transport.chappe.api.HttpVersion.HTTP_2) return;
        long held = sourceSwap.writeLock();
        try {
            Request kept;
            try {
                kept = RequestCopy.of(chappe);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "the request could not be copied when its exchange ended", e);
                kept = EndedRequest.INSTANCE;
            }
            source.compareAndSet(chappe, kept); // only the first end of the exchange swaps
        } finally {
            sourceSwap.unlockWrite(held);
        }
    }

    /**
     * Chappe completed the response (trailers included) and released it, on its own thread, before it
     * recycles its request over HTTP/1.x (BUG-20261216-03): a request that kept no copy of its own
     * ({@link #keepOwnCopy()}, an async request) reads as ended from now on, every read throwing
     * {@link IllegalStateException} ({@link EndedRequest}). A thread the application started without an
     * async cycle, and that outlives {@code service()}, then never reads the next request of the
     * connection (Servlet 6.1 section 3.13 leaves that use undefined). It costs the uncontended write
     * lock and one compare-and-set, no allocation; HTTP/2 hands each stream a request nothing recycles,
     * which is left as it is. Never throws.
     */
    void endExchange() {
        if (chappe == null || chappe.version() == io.vidocq.transport.chappe.api.HttpVersion.HTTP_2) return;
        long held = sourceSwap.writeLock();
        try {
            source.compareAndSet(chappe, EndedRequest.INSTANCE); // a kept copy stays
        } finally {
            sourceSwap.unlockWrite(held);
        }
    }

    /**
     * The client certificate chain of the connection, leaf first, as the TLS handshake delivered it:
     * a fresh array, empty on a plain connection or when the client sent no certificate. It is read
     * from the connection, never from the request attribute an application can change.
     */
    public X509Certificate[] peerCertificates() {
        return chappe == null ? new X509Certificate[0] : chappe.tls()
                .map(t -> t.peerCertificates().toArray(X509Certificate[]::new)).orElseGet(() -> new X509Certificate[0]);
    }

    private Identity identity;
    private String authType;
    private String canonicalPath;

    /**
     * Records the canonical request path (section 3.5.2, {@link io.vidocq.jakartaee.foy.internal.http.RequestPaths}),
     * computed once by the bridge.
     */
    public void setCanonicalPath(String canonicalPath) { this.canonicalPath = canonicalPath; }

    /**
     * The canonical (decoded, normalised, context-relative) request path, as used for servlet and
     * filter mapping and security constraints; {@code null} for a request the bridge did not build.
     */
    public String canonicalPath() { return canonicalPath; }

    /**
     * The decoded, canonical, context-relative path a zero-argument {@code AsyncContext.dispatch()}
     * targets (section 2.3.3.3): the decoded target path of the innermost container forward or
     * async dispatch in the wrapper chain (not its encoded request URI), else the canonical path of
     * the container request. Application wrappers are looked through, so a
     * wrapped request never falls back to the raw, encoded {@code getRequestURI()}. Returns
     * {@code null} when {@code request} wraps no HTTP request.
     */
    public static String canonicalDispatchPath(jakarta.servlet.ServletRequest request) {
        jakarta.servlet.ServletRequest r = request;
        while (r instanceof jakarta.servlet.ServletRequestWrapper w && !decidesDispatchPath(r)) r = w.getRequest();
        return r == null ? null : dispatchPathOf(r);
    }

    /** Whether {@code r} carries the dispatch path itself: the container request, a forward or an async dispatch. */
    private static boolean decidesDispatchPath(jakarta.servlet.ServletRequest r) {
        return r instanceof HttpServletRequestImpl || (r instanceof ForwardedRequest f && !f.isNamed())
                || r instanceof AsyncDispatchRequest;
    }

    /** The dispatch path of {@code r}, a request that decides it or the innermost one of the chain. */
    private static String dispatchPathOf(jakarta.servlet.ServletRequest r) {
        if (r instanceof HttpServletRequestImpl impl) {
            return impl.canonicalPath == null ? withoutContextPath(impl) : impl.canonicalPath;
        }
        if (r instanceof ForwardedRequest f && !f.isNamed()) return f.target().path();
        if (r instanceof AsyncDispatchRequest a) return a.target().path();
        return r instanceof HttpServletRequest h ? withoutContextPath(h) : null;
    }

    /** {@code getRequestURI()} without the leading {@code getContextPath()} it is built from. */
    private static String withoutContextPath(HttpServletRequest h) {
        String uri = h.getRequestURI();
        String cp = h.getContextPath();
        if (uri == null || cp == null || cp.isEmpty() || !uri.startsWith(cp)) return uri;
        String rest = uri.substring(cp.length());
        return rest.isEmpty() ? "/" : rest;
    }

    /**
     * Binds (or, with {@code null}, clears) the caller identity of this request and its auth type. The session this
     * request uses is then used by an authenticated caller: it never makes room for another while this request runs
     * (BUG-20261219-53).
     */
    public void bindIdentity(Identity identity, String authType) {
        this.identity = identity;
        this.authType = identity == null ? null : authType;
        HttpSessionImpl session = currentSession;
        if (identity != null && session != null) session.useByCaller();
    }

    public Identity identity() { return identity; }

    /**
     * The servlet a dispatch thread is executing, for {@code security-role-ref} resolution
     * (section 13.3). {@code thread} is the dispatch thread that entered it: any other thread (an
     * {@code AsyncContext.start} Runnable, an application thread) never sees the forward/include
     * scoping of the dispatch thread.
     */
    public record ServletScope(String servletName, Thread thread) {}

    private volatile ServletScope servletScope;
    /** The servlet executing when the current async cycle started (section 13.3 on async threads). */
    private volatile String asyncServletName;

    /**
     * Marks {@code servletName} as the servlet now executing on the calling thread, for
     * {@code security-role-ref} resolution (section 13.3), and returns the previous scope for
     * {@link #leaveServlet}.
     */
    public ServletScope enterServlet(String servletName) {
        ServletScope previous = servletScope;
        servletScope = new ServletScope(servletName, Thread.currentThread());
        return previous;
    }

    /** Restores the scope that {@link #enterServlet} returned. */
    public void leaveServlet(ServletScope previous) { servletScope = previous; }

    /**
     * The servlet whose {@code security-role-ref}s apply to the calling thread: the servlet the
     * thread is dispatching to, or, on any other thread, the servlet that started the async cycle
     * (as Tomcat does), so a Runnable passed to {@code AsyncContext.start} answers
     * {@code isUserInRole} deterministically whatever the dispatch thread is doing.
     */
    private String executingServletName() {
        ServletScope scope = servletScope;
        if (scope != null && Thread.currentThread().equals(scope.thread())) return scope.servletName();
        String async = asyncServletName;
        if (async != null) return async;
        return scope == null ? null : scope.servletName();
    }

    // ---- Request line & URI ----

    @Override public String getAuthType() { return authType; }
    @Override public String getMethod() { return fromChappe(r -> r.method().name()); }
    /** {@code protocol/major.minor}, as the Servlet Javadoc requires: HTTP/2 is {@code HTTP/2.0}. */
    @Override public String getProtocol() {
        return switch (version()) {
            case HTTP_1_0 -> "HTTP/1.0";
            case HTTP_1_1 -> "HTTP/1.1";
            case HTTP_2 -> "HTTP/2.0";
        };
    }
    /** The HTTP version of the request: connection-level, so read from chappe's request at any time. */
    private io.vidocq.transport.chappe.api.HttpVersion version() { return fromChappe(Request::version); }
    @Override public String getScheme() { return fromChappe(Request::scheme); }
    @Override public boolean isSecure() { return fromChappe(Request::isSecure); }
    /** The request URI as received: neither decoded nor normalised, path parameters included. */
    @Override public String getRequestURI() { return fromChappe(Request::path); }
    @Override public StringBuffer getRequestURL() {
        StringBuffer sb = new StringBuffer();
        String scheme = getScheme();
        sb.append(scheme).append("://").append(getServerName());
        int port = getServerPort();
        if (("http".equals(scheme) && port != 80)
                || ("https".equals(scheme) && port != 443)) {
            sb.append(':').append(port);
        }
        sb.append(getRequestURI());
        return sb;
    }
    @Override public String getContextPath() {
        // Servlet 6.1 §3.5: for the root context "/", getContextPath() must
        // return an empty string. For "/foo", return "/foo".
        return "/".equals(contextPath) ? "" : contextPath;
    }
    /** Slice of the canonical, decoded request path (section 3.5.2). */
    @Override public String getServletPath() { return servletPath; }
    @Override public String getPathInfo() { return pathInfo; }
    @Override public String getPathTranslated() { return null; }
    @Override public String getQueryString() {
        String q = fromChappe(Request::query);
        return q == null || q.isEmpty() ? null : q;
    }
    /** Source of {@link #getRequestId()}: unique within the JVM, never reused. */
    private static final java.util.concurrent.atomic.AtomicLong REQUEST_IDS =
            new java.util.concurrent.atomic.AtomicLong();
    /** A decimal counter value, unique for the lifetime of the JVM, assigned when the request is built. */
    private final String requestId = Long.toString(REQUEST_IDS.incrementAndGet());

    @Override public String getRequestId() { return requestId; }

    /** {@code ""} on HTTP/1.x; on HTTP/2, the stream identifier Chappe reports. */
    @Override public String getProtocolRequestId() {
        var stream = fromChappe(Request::streamId);
        return stream.isPresent() ? Integer.toString(stream.getAsInt()) : "";
    }

    // ---- Headers ----

    @Override public String getHeader(String name) {
        return fromChappe(r -> r.headers().firstOrNull(name));
    }
    @Override public Enumeration<String> getHeaders(String name) {
        return Collections.enumeration(fromChappe(r -> List.copyOf(r.headers().all(name))));
    }
    @Override public Enumeration<String> getHeaderNames() {
        return Collections.enumeration(fromChappe(r -> {
            List<String> names = new ArrayList<>();
            for (var e : r.headers()) names.add(e.name());
            return names;
        }));
    }
    @Override public int getIntHeader(String name) {
        String v = getHeader(name);
        if (v == null) return -1;
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            // The value reaches the server log through the message: its control characters are escaped
            // (BUG-20261212-13).
            String escaped = ControlCharacters.escape(v);
            if (escaped.equals(v)) throw e;
            throw new NumberFormatException("For input string: \"" + escaped + "\"");
        }
    }
    @Override public long getDateHeader(String name) {
        String v = getHeader(name);
        if (v == null) return -1;
        // Servlet 6.1 §3.4: supports RFC 7231 IMF-fixdate + the legacy RFC 850/ANSI-C formats.
        try {
            return java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli();
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot parse date header '" + ControlCharacters.escape(name) + "': "
                    + ControlCharacters.escape(v), e);
        }
    }
    @Override public String getContentType() { return getHeader("Content-Type"); }
    @Override public int getContentLength() {
        long l = getContentLengthLong();
        return l > Integer.MAX_VALUE ? -1 : (int) l;
    }
    /**
     * The Content-Length as one non-negative decimal number (RFC 9110 section 8.6), or -1, the Servlet API's
     * "length not known", when it is absent or anything else: a list such as {@code 5, 5}, a sign, a value past
     * {@code Long.MAX_VALUE}. Never throws (BUG-20261210-51).
     */
    @Override public long getContentLengthLong() {
        String v = getHeader("Content-Length");
        return v == null ? -1 : contentLength(v.strip());
    }

    /** {@code value} as a non-negative decimal number, or -1 when it is not one or does not fit a {@code long}. */
    static long contentLength(String value) {
        if (value.isEmpty()) return -1;
        long length = 0;
        for (int i = 0; i < value.length(); i++) {
            int digit = value.charAt(i) - '0';
            if (digit < 0 || digit > 9 || length > (Long.MAX_VALUE - digit) / 10) return -1;
            length = length * 10 + digit;
        }
        return length;
    }

    // ---- Parameters (query string, then form body — Servlet 6.1 §3.1) ----
    //
    // chappe.query() is parsed here rather than read from chappe.queryParams() to keep multiple
    // values (?p=a&p=b gives {"p": ["a","b"]}); queryParams() is a String-to-String map, one value
    // per key.

    /** Published once complete: a reader on another thread never sees a map still being filled. */
    private volatile Map<String, List<String>> parsedParams;
    /** A body read for the parameters failed: it propagated once and is never attempted again. */
    private boolean paramsBodyFailed;
    /**
     * The query string alone went over {@link RequestLimits#maxParameterCount()}: it propagated once,
     * and the request has no parameter from then on (its body is left unread).
     */
    private boolean paramsQueryFailed;
    /**
     * True once the container consumed the body itself (form parameters, and multipart parts):
     * getInputStream()/getReader() then return an empty stream (section 3.1.1).
     */
    private boolean bodyConsumedByContainer;

    /**
     * The request parameters: the query string first, then the body (section 3.1.1). The map is
     * built locally and published once complete. A refused or failed body read propagates once and
     * leaves the query-string parameters; the body is never read a second time. A multipart body
     * feeds them when it is a POST to a servlet with a multipart configuration, or once getParts()
     * parsed it. Read before any servlet runs (a request listener, a FORM login check), a multipart
     * POST gives the query-string parameters without caching them, so the servlet later sees its fields.
     * The query string and the body together give at most {@link RequestLimits#maxParameterCount()}
     * values: the source that goes over is refused as a whole ({@link TooManyParametersException}).
     */
    private Map<String, List<String>> parameters() {
        var cached = parsedParams;
        if (cached != null) return cached;
        var out = new java.util.LinkedHashMap<String, List<String>>();
        if (paramsQueryFailed) return publishParams(out);
        var count = new ParameterCount(limits().maxParameterCount(), 0);
        try {
            decodeInto(out, fromChappe(Request::query), StandardCharsets.UTF_8, count);
        } catch (TooManyParametersException e) {
            paramsQueryFailed = true;
            paramsBodyFailed = true;
            throw e;
        }
        if (paramsBodyFailed) return publishParams(out);
        try {
            if (!addBodyParameters(out, count)) return out; // no servlet yet: decide once one runs (F-05)
        } catch (IOException e) {
            paramsBodyFailed = true;
            throw new java.io.UncheckedIOException("cannot read the multipart body", e);
        } catch (ServletException e) {
            paramsBodyFailed = true;
            throw new IllegalStateException(e); // unreachable: the media type was checked
        } catch (RuntimeException e) {
            paramsBodyFailed = true;
            throw e;
        }
        return publishParams(out);
    }

    /**
     * Adds the parameters of the body to {@code out}: the fields of the parts already parsed, a form
     * body, or a multipart POST to a servlet with a multipart configuration. {@code false} when a
     * multipart POST is read before any servlet runs: its fields wait for the servlet (F-05).
     */
    private boolean addBodyParameters(Map<String, List<String>> out, ParameterCount count)
            throws IOException, ServletException {
        if (parsedParts != null) {
            appendPartFields(out, count);
            return true;
        }
        if (formBodyReadFirst != null || formBodyReadFirstFailure != null) {
            decodeInto(out, formBodyReadFirst(), formBodyCharset(), count);
            return true;
        }
        if (inputStream != null || reader != null || bodyConsumedByContainer) return true;
        if (isFormPost()) {
            decodeInto(out, readFormBody(), formBodyCharset(), count);
            return true;
        }
        if (partsFailure != null || !"POST".equalsIgnoreCase(getMethod()) || !isMultipart()) return true;
        if (multipartConfig() == null) return executingServletName() != null;
        parts();
        appendPartFields(out, count);
        return true;
    }

    private Map<String, List<String>> publishParams(Map<String, List<String>> complete) {
        // The plain flag before the volatile publish: a reader that sees the map sees the flag.
        if (parsedParts != null) partFieldsMerged = true;
        parsedParams = complete;
        return complete;
    }

    /**
     * Hands the body to the container (form parameters, parts) through the tracked stream, so trailer
     * readiness and the end-of-request hand-back see the read. From now on the application's
     * getInputStream()/getReader() get an empty stream (section 3.1.1) and the request encoding no
     * longer changes (section 3.12).
     */
    private ServletInputStreamImpl containerBody() {
        bodyConsumedByContainer = true;
        encodingLocked = true;
        trackedBody = new ServletInputStreamImpl(bodySource(), nonBlockingHost);
        containerStream = trackedBody;
        return trackedBody;
    }

    /**
     * The body stream the container read (form parameters, parts). A later getInputStream() or
     * getReader() replaces {@link #trackedBody} with an empty stream; trailer readiness still
     * follows the real body.
     */
    private volatile ServletInputStreamImpl containerStream;

    /**
     * The urlencoded body as ISO-8859-1 text (the percent-decoding applies the request charset),
     * bounded by {@link RequestLimits#maxFormBodySize()}: a declared Content-Length above it is refused
     * without reading, a chunked body once it passes it.
     *
     * @throws IllegalStateException when the body exceeds maxFormBodySize
     * @throws java.io.UncheckedIOException when the body cannot be read
     */
    private String readFormBody() {
        long cap = limits().maxFormBodySize();
        long declared = getContentLengthLong();
        if (cap >= 0 && declared > cap) {
            bodyConsumedByContainer = true;
            throw new IllegalStateException("the form body (" + declared + " bytes) exceeds maxFormBodySize ("
                    + cap + " bytes)");
        }
        byte[] raw;
        try {
            java.io.InputStream in = containerBody();
            raw = cap < 0 ? in.readAllBytes() : in.readNBytes((int) Math.min(cap + 1, Integer.MAX_VALUE - 8L));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("cannot read the form body", e);
        }
        if (cap >= 0 && raw.length > cap) {
            throw new IllegalStateException("the form body exceeds maxFormBodySize (" + cap + " bytes)");
        }
        return new String(raw, StandardCharsets.ISO_8859_1);
    }

    /** The urlencoded body {@link #readFormBodyFirst()} read, or {@code null}. */
    private String formBodyReadFirst;
    /** What {@link #readFormBodyFirst()} failed with, thrown when the parameters are first asked for. */
    private RuntimeException formBodyReadFirstFailure;

    /**
     * Reads the urlencoded body of a form POST now, before the request begins the access of its session: a FORM
     * login action (BUG-20261214-27). A session in use never makes room at the live session limit, and a body sent
     * slowly would keep it in use for as long as its client likes. Only the bytes are read: they are decoded when the
     * parameters are first asked for, so a request character encoding set before then (a request listener) still
     * applies, and a failure of the read (the body over maxFormBodySize, a read that fails or times out) propagates
     * then, as it would have. From now on the body belongs to the container (section 3.1.1).
     */
    public void readFormBodyFirst() {
        if (formBodyReadFirst != null || formBodyReadFirstFailure != null || bodyConsumedByContainer
                || inputStream != null || reader != null || !isFormPost()) {
            return;
        }
        boolean locked = encodingLocked;
        try {
            formBodyReadFirst = readFormBody();
        } catch (RuntimeException e) {
            formBodyReadFirstFailure = e;
        } finally {
            encodingLocked = locked;
        }
    }

    /** The body {@link #readFormBodyFirst()} read, or its failure; the request encoding no longer changes. */
    private String formBodyReadFirst() {
        encodingLocked = true;
        if (formBodyReadFirstFailure != null) throw formBodyReadFirstFailure;
        return formBodyReadFirst;
    }

    /** Body charset for form parameters; unknown or illegal names fall back to ISO-8859-1. */
    private Charset formBodyCharset() {
        String enc = getCharacterEncoding();
        if (enc == null) return StandardCharsets.ISO_8859_1;
        try {
            return Charset.forName(enc);
        } catch (RuntimeException _) {
            return StandardCharsets.ISO_8859_1;
        }
    }

    private boolean isFormPost() {
        return "POST".equalsIgnoreCase(getMethod()) && "application/x-www-form-urlencoded".equalsIgnoreCase(mediaType());
    }

    /** The media type of the Content-Type (no parameter, trimmed), or {@code null}. */
    private String mediaType() {
        String ct = getContentType();
        if (ct == null) return null;
        int semi = ct.indexOf(';');
        return (semi < 0 ? ct : ct.substring(0, semi)).trim();
    }

    /**
     * Decodes the {@code &}-separated pairs of {@code encoded} into {@code out}, one pair at a time:
     * nothing is allocated for a pair before {@code count} accepted it, and the parse stops at the
     * first pair over the limit. A pair with an empty name is no parameter and is not counted.
     *
     * @throws TooManyParametersException when {@code count} refuses a pair
     */
    static void decodeInto(Map<String, List<String>> out, String encoded, Charset cs, ParameterCount count) {
        if (encoded == null || encoded.isEmpty()) return;
        int length = encoded.length();
        int start = 0;
        while (start <= length) {
            int amp = encoded.indexOf('&', start);
            int end = amp < 0 ? length : amp;
            int eq = encoded.indexOf('=', start, end);
            int nameEnd = eq < 0 ? end : eq;
            if (nameEnd > start) {
                count.add();
                addDecoded(out, encoded.substring(start, nameEnd), eq < 0 ? "" : encoded.substring(eq + 1, end), cs);
            }
            start = end + 1;
        }
    }

    /** Adds one {@code name=value} pair once decoded; a malformed %-encoding skips this pair only. */
    static void addDecoded(Map<String, List<String>> out, String encodedName, String encodedValue,
                                   Charset cs) {
        String name;
        String value;
        try {
            name = java.net.URLDecoder.decode(encodedName, cs);
            value = java.net.URLDecoder.decode(encodedValue, cs);
        } catch (IllegalArgumentException _) {
            return;
        }
        // Most names carry one value: a list sized for one, not the default ten.
        out.computeIfAbsent(name, _ -> new ArrayList<>(1)).add(value);
    }

    /**
     * The parameter values of one request counted against {@link RequestLimits#maxParameterCount()}
     * ({@code -1}: no limit), across the query string and the body, and across a dispatch query string
     * and the parameters it is merged with ({@link DispatchParameters}).
     */
    static final class ParameterCount {
        private final int max;
        private int count;

        ParameterCount(int max, int already) {
            this.max = max;
            this.count = already;
        }

        /**
         * Counts one more value.
         *
         * @throws TooManyParametersException when it goes over the limit
         */
        void add() {
            if (max >= 0 && ++count > max) throw new TooManyParametersException(max);
        }
    }

    @Override public String getParameter(String name) {
        List<String> v = parameters().get(name);
        return v == null || v.isEmpty() ? null : v.get(0);
    }
    @Override public Enumeration<String> getParameterNames() {
        return Collections.enumeration(parameters().keySet());
    }
    @Override public String[] getParameterValues(String name) {
        List<String> v = parameters().get(name);
        return v == null ? null : v.toArray(new String[0]);
    }
    @Override public Map<String, String[]> getParameterMap() {
        Map<String, String[]> map = new HashMap<>();
        for (var e : parameters().entrySet()) {
            map.put(e.getKey(), e.getValue().toArray(new String[0]));
        }
        return Collections.unmodifiableMap(map);
    }

    // ---- Body ----

    private boolean encodingLocked;

    /** Body stream wrapper kept for EOF tracking ({@link #isTrailerFieldsReady()}). */
    private volatile ServletInputStreamImpl trackedBody;

    // ---- Non-blocking I/O (Servlet 6.1 section 3.7) ----

    private final Object callbacksMonitor = new Object();
    /** Created on first use; guarded by {@link #callbacksMonitor}. */
    private CallbackSerializer callbacks;
    /** A dispatch is running: listener callbacks wait. Guarded by {@link #callbacksMonitor}. */
    private boolean callbacksHeld = true;
    /**
     * Non-blocking input and output are allowed once async started (an upgraded connection gets its own
     * streams, see {@link #upgrade}); failures fail the open cycle.
     */
    private final NonBlockingHost nonBlockingHost = new NonBlockingHost() {
        @Override public boolean nonBlockingAllowed() { return isAsyncStarted(); }
        @Override public CallbackSerializer callbacks() { return callbackSerializer(); }
        @Override public ClassLoader listenerLoader() { return ContextLoaderScope.applicationLoaderOf(listenerContext()); }
        @Override public void failed(Throwable t) {
            var cycle = asyncContext;
            if (cycle != null) cycle.fail(t);
        }

        // The application a read or write listener set now belongs to: the context of the dispatch
        // running now (a cross-context target's own), else, from an AsyncContext.start thread or any
        // thread outside a dispatch, the context of the open async cycle.
        private ServletContext listenerContext() {
            ServletContext c = dispatchContext.get();
            if (c != null) return c;
            var cycle = asyncContext;
            return cycle != null ? cycle.applicationContext() : servletContext;
        }
    };

    /** The non-blocking I/O host shared by the request body and the response output. */
    NonBlockingHost nonBlockingHost() { return nonBlockingHost; }

    /**
     * The request's listener callback serializer. Each read or write listener's callbacks run with
     * the loader of the context that set it ({@link NonBlockingHost#listenerLoader()}); the request's
     * own application loader is the serializer's default.
     */
    CallbackSerializer callbackSerializer() {
        synchronized (callbacksMonitor) {
            if (callbacks == null) {
                callbacks = new CallbackSerializer(ContextLoaderScope.applicationLoaderOf(servletContext));
                if (callbacksHeld) callbacks.hold();
            }
            return callbacks;
        }
    }

    /**
     * A dispatch (REQUEST or ASYNC) is about to run: listener callbacks wait for it, and the one in
     * progress finishes first. Called by the bridge on the pipeline thread.
     */
    void holdCallbacks() {
        CallbackSerializer s;
        synchronized (callbacksMonitor) {
            callbacksHeld = true;
            s = callbacks;
        }
        if (s != null) s.hold();
    }

    /** The dispatch returned: listener callbacks may run. Called by the bridge on the pipeline thread. */
    void releaseCallbacks() {
        CallbackSerializer s;
        synchronized (callbacksMonitor) {
            callbacksHeld = false;
            s = callbacks;
        }
        if (s != null) s.release();
    }

    /**
     * The async processing is over: no listener callback runs any more (the one in progress
     * finishes first) and the body pump stops after its current read. Never waits for that read: a
     * silent client must not hold the response back. On HTTP/2 the read (a DATA queue) is
     * interrupted now. On HTTP/1.x it is not interrupted yet, since that closes the connection,
     * which must first deliver the response: {@link #handBackInput()} does it once the response is
     * written. Idempotent.
     */
    void endNonBlockingIo() {
        CallbackSerializer s;
        synchronized (callbacksMonitor) {
            callbacksHeld = true;
            s = callbacks;
        }
        if (s != null) s.close();
        var body = trackedBody;
        if (body != null) body.endNonBlocking(version() == io.vidocq.transport.chappe.api.HttpVersion.HTTP_2);
    }

    /**
     * Whether chappe must wait for the body pump before it reads the body itself (HTTP/1.x: the
     * unread body is drained on the connection after the response; HTTP/2 needs no hand-back).
     */
    boolean needsInputHandBack() {
        // The container asks once the pipeline ended, before chappe may recycle its request: read it
        // directly, whatever the request reads now (an EndedRequest throws).
        if (chappe.version() == io.vidocq.transport.chappe.api.HttpVersion.HTTP_2) return false;
        var body = trackedBody;
        return body != null && body.pumpAlive();
    }

    /**
     * Called once the response is delivered (its body released, on a normal or a failed exit):
     * the body pump lets go of chappe's body ({@link ServletInputStreamImpl#handBack()}), so chappe
     * drains the unread body alone. Bounded: a pump still blocked on a silent upload is
     * interrupted, which closes the connection. No-op without a pump.
     */
    void handBackInput() {
        // On chappe's thread, while it releases the response body: its request is not recycled yet.
        if (chappe.version() == io.vidocq.transport.chappe.api.HttpVersion.HTTP_2) return;
        var body = trackedBody;
        if (body != null) body.handBack();
    }

    /** The ceilings the embedder configured for this context. */
    private RequestLimits limits() {
        return servletContext instanceof VidocqServletContext v ? v.requestLimits() : RequestLimits.DEFAULTS;
    }

    /** {@link RequestLimits#maxParameterCount()} of this request's context, for its dispatch views. */
    int maxParameterCount() {
        return limits().maxParameterCount();
    }

    /**
     * Chappe's body stream. A body that declares no Content-Length (HTTP/1.1 chunked, HTTP/2 without
     * content-length) is bounded by {@link RequestLimits#maxChunkedRequestBodySize()}: chappe bounds
     * only Content-Length bodies ({@code ServerConfig.maxRequestSize}).
     */
    private java.io.InputStream bodySource() {
        java.io.InputStream raw = fromChappe(Request::body).asInputStream();
        long cap = limits().maxChunkedRequestBodySize();
        if (cap < 0 || getHeader("Content-Length") != null) return raw;
        return new BoundedInputStream(raw, cap);
    }

    @Override public ServletInputStream getInputStream() throws IOException {
        if (reader != null) throw new IllegalStateException("getReader() already called");
        if (inputStream == null) {
            java.io.InputStream bodyStream = bodyConsumedByContainer
                    ? java.io.InputStream.nullInputStream()
                    : bodySource();
            trackedBody = new ServletInputStreamImpl(bodyStream, nonBlockingHost);
            inputStream = trackedBody;
            encodingLocked = true;
        }
        return inputStream;
    }
    @Override public BufferedReader getReader() throws IOException {
        if (inputStream != null) throw new IllegalStateException("getInputStream() already called");
        if (reader == null) {
            String enc = getCharacterEncoding();
            Charset cs;
            try {
                cs = enc == null ? StandardCharsets.UTF_8 : Charset.forName(enc);
            } catch (RuntimeException _) {
                // Servlet 6.1 section 3.11: an invalid encoding gives UnsupportedEncodingException. The name
                // comes from the Content-Type of the request: its control characters are escaped (BUG-20261212-13).
                throw new java.io.UnsupportedEncodingException(ControlCharacters.escape(enc));
            }
            java.io.InputStream bodyStream = bodyConsumedByContainer
                    ? java.io.InputStream.nullInputStream()
                    : bodySource();
            trackedBody = new ServletInputStreamImpl(bodyStream, nonBlockingHost);
            reader = new BufferedReader(new InputStreamReader(trackedBody, cs));
            encodingLocked = true;
        }
        return reader;
    }

    // ---- Trailer fields (Servlet 6.1, HTTP/1.1 chunked + HTTP/2) ----

    @Override public Map<String, String> getTrailerFields() {
        var trailers = fromChappe(Request::trailers);
        if (trailers.isEmpty()) return Map.of();
        var out = new java.util.LinkedHashMap<String, String>();
        for (var e : trailers) {
            // Spec: keys are lowercase, without any validation or merging
            out.put(e.name().toLowerCase(Locale.ROOT), e.value());
        }
        return out;
    }

    @Override public boolean isTrailerFieldsReady() {
        // Ready unless a chunked body is still being decoded: chappe delivers
        // the parsed trailers when the terminal chunk has been consumed, i.e.
        // exactly when the body stream reaches EOF.
        if (!"chunked".equalsIgnoreCase(getHeader("Transfer-Encoding"))) {
            return true;
        }
        var container = containerStream;
        if (container != null && container.isFinished()) return true;
        var body = trackedBody;
        return body != null && body.isFinished();
    }
    @Override public String getCharacterEncoding() {
        if (characterEncoding != null) return characterEncoding;
        // Servlet 6.1 section 3.11: a "charset=" in the Content-Type header wins.
        String ct = getHeader("Content-Type");
        if (ct != null) {
            int idx = ct.toLowerCase(Locale.ROOT).indexOf("charset=");
            if (idx >= 0) {
                String v = ct.substring(idx + 8);
                int semi = v.indexOf(';');
                if (semi >= 0) v = v.substring(0, semi);
                v = v.trim();
                if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                    v = v.substring(1, v.length() - 1).trim();
                }
                return v;
            }
        }
        // No client charset: the context's default request encoding (descriptor or setter), if any.
        return servletContext instanceof VidocqServletContext v
                ? v.configuredRequestCharacterEncoding() : null;
    }
    @Override public void setCharacterEncoding(String env) throws java.io.UnsupportedEncodingException {
        // Servlet 6.1 section 3.12: a no-op once the body was read (getReader(), getInputStream(), form parameters).
        if (encodingLocked) return;
        if (env != null && !Charset.isSupported(env)) {
            throw new java.io.UnsupportedEncodingException(ControlCharacters.escape(env));
        }
        this.characterEncoding = env;
    }
    @Override public void setCharacterEncoding(Charset encoding) {
        if (encodingLocked) return;
        this.characterEncoding = encoding == null ? null : encoding.name();
    }

    // ---- Connection / server ----

    /**
     * The host of the {@code Host} header, a bracketed IPv6 literal with its brackets; the address of the
     * listener when the request has no {@code Host}.
     */
    @Override public String getServerName() {
        String host = getHeader("Host");
        if (host != null) {
            int idx = portSeparator(host);
            return idx < 0 ? host : host.substring(0, idx);
        }
        var local = localAddress();
        return local != null ? local.getHostString() : "localhost";
    }

    /*
     * The addresses go through fromChappe too: a handler in front of the bridge may hand over a request
     * whose addresses come from its headers (a forwarding proxy's), which chappe recycles.
     */
    private java.net.InetSocketAddress localAddress() { return fromChappe(Request::localAddress); }
    private java.net.InetSocketAddress remoteAddress() { return fromChappe(Request::remoteAddress); }
    /**
     * The port of the {@code Host} header. A {@code Host} without a port is on the default port of the scheme
     * (RFC 9110 section 4.2), the one the client reached: behind a reverse proxy or a port mapping, that is not
     * the port of the listener. The port of the listener answers when the request has no {@code Host}, or a
     * port that is none.
     */
    @Override public int getServerPort() {
        String host = getHeader("Host");
        if (host != null) {
            int idx = portSeparator(host);
            if (idx < 0 || idx == host.length() - 1) return isSecure() ? 443 : 80;
            int port = portOf(host, idx + 1);
            if (port >= 0) return port;
        }
        var local = localAddress();
        return local != null ? local.getPort() : -1;
    }

    /** The index of the {@code ':'} before the port of a {@code Host} value, after the brackets of an IPv6
     *  literal; -1 without a port. */
    private static int portSeparator(String host) {
        int bracket = host.startsWith("[") ? host.indexOf(']') : -1;
        return host.indexOf(':', bracket + 1);
    }

    /** The port written from {@code start}, 0 to 65535; -1 for anything else. */
    private static int portOf(String host, int start) {
        if (host.length() - start > 5) return -1;
        int port = 0;
        for (int i = start; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c < '0' || c > '9') return -1;
            port = port * 10 + (c - '0');
        }
        return port <= 65_535 ? port : -1;
    }
    @Override public String getRemoteAddr() {
        var addr = remoteAddress();
        return addr == null ? "" : addr.getAddress().getHostAddress();
    }
    @Override public String getRemoteHost() {
        var addr = remoteAddress();
        return addr == null ? "" : addr.getHostString();
    }
    @Override public int getRemotePort() {
        var addr = remoteAddress();
        return addr == null ? -1 : addr.getPort();
    }
    @Override public String getLocalAddr() {
        var addr = localAddress();
        return addr == null ? "" : addr.getAddress().getHostAddress();
    }
    @Override public String getLocalName() {
        var addr = localAddress();
        return addr == null ? "" : addr.getHostString();
    }
    @Override public int getLocalPort() {
        var addr = localAddress();
        return addr == null ? -1 : addr.getPort();
    }

    // ---- Attributes ----

    @Override public Object getAttribute(String name) { return attributes.get(name); }
    @Override public Enumeration<String> getAttributeNames() {
        return Collections.enumeration(attributes.keySet());
    }
    @Override public void setAttribute(String name, Object o) {
        if (o == null) { removeAttribute(name); return; }
        Object previous = attributes.put(name, o);
        io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry reg = servletContextRegistry();
        if (reg == null) return;
        if (previous == null) reg.fireRequestAttributeAdded(servletContext, this, name, o);
        else reg.fireRequestAttributeReplaced(servletContext, this, name, previous);
    }
    @Override public void removeAttribute(String name) {
        Object previous = attributes.remove(name);
        if (previous == null) return;
        var reg = servletContextRegistry();
        if (reg != null) reg.fireRequestAttributeRemoved(servletContext, this, name, previous);
    }

    private io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry servletContextRegistry() {
        if (servletContext instanceof VidocqServletContext v) {
            return v.listenerRegistry();
        }
        return null;
    }

    // ---- Locale ----

    @Override public Locale getLocale() {
        var list = acceptedLocales();
        return list.isEmpty() ? Locale.getDefault() : list.get(0);
    }
    @Override public Enumeration<Locale> getLocales() {
        var list = acceptedLocales();
        return Collections.enumeration(list.isEmpty() ? List.of(Locale.getDefault()) : list);
    }

    /** Parses the {@code Accept-Language} header (RFC 7231 §5.3.5) into a list sorted by quality. */
    private List<Locale> acceptedLocales() {
        String h = getHeader("Accept-Language");
        if (h == null || h.isBlank()) return List.of();
        var items = new ArrayList<LanguageRange>();
        for (String raw : h.split(",", -1)) {
            String token = raw.trim();
            LanguageRange range = token.isEmpty() ? null : LanguageRange.parse(token, items.size());
            if (range != null) items.add(range);
        }
        items.sort((a, b) -> {
            int c = Double.compare(b.q(), a.q());
            return c != 0 ? c : Integer.compare(a.order(), b.order());
        });
        return items.stream().filter(t -> t.q() > 0).map(LanguageRange::locale).toList();
    }

    /** One {@code Accept-Language} entry: its locale, its quality and its position in the header. */
    private record LanguageRange(Locale locale, double q, int order) {

        /** Parses {@code token} (a tag and its parameters); {@code null} for a tag that is not a valid locale. */
        static LanguageRange parse(String token, int order) {
            int semi = token.indexOf(';');
            String tag = semi >= 0 ? token.substring(0, semi).trim() : token;
            double q = semi >= 0 ? quality(token.substring(semi + 1)) : 1.0;
            try {
                return new LanguageRange(Locale.forLanguageTag(tag), q, order);
            } catch (RuntimeException _) {
                return null; // an invalid tag is skipped
            }
        }

        /** The last valid {@code q=} parameter of {@code params}, 1 by default. */
        private static double quality(String params) {
            double q = 1.0;
            for (String raw : params.split(";", -1)) {
                String p = raw.trim();
                if (p.startsWith("q=")) q = parseOr(p.substring(2), q);
            }
            return q;
        }

        private static double parseOr(String number, double fallback) {
            try {
                return Double.parseDouble(number);
            } catch (NumberFormatException _) {
                return fallback; // a malformed quality is ignored
            }
        }
    }

    // ---- Dispatcher / context ----

    private DispatcherType dispatcherType = DispatcherType.REQUEST;
    public void setDispatcherType(DispatcherType type) {
        if (type != null) this.dispatcherType = type;
    }
    @Override public DispatcherType getDispatcherType() { return dispatcherType; }

    private volatile boolean upgradable;
    /**
     * Opens or closes the only span in which {@link #upgrade} is allowed: the REQUEST dispatch whose
     * result the bridge reads (nested forwards and includes included). Error, async and any later
     * dispatch run outside it, so an upgrade there could never be carried out. Closed by default.
     */
    void upgradable(boolean upgradable) { this.upgradable = upgradable; }
    @Override public ServletContext getServletContext() { return servletContext; }
    @Override public RequestDispatcher getRequestDispatcher(String path) {
        if (path == null) return null;
        // Section 9.1: the dispatcher path is context-relative; a relative path is resolved
        // against the parent of the current servlet path + path info. The context path is
        // never prepended (ServletContext#getRequestDispatcher takes a context-relative path).
        // The current path is decoded: a '?' in it never starts the dispatch query (BUG-20261204-12).
        if (path.startsWith("/")) return servletContext.getRequestDispatcher(path);
        return DispatchParameters.relativeDispatcher(servletPath, pathInfo, path, servletContext,
                servletContext::getRequestDispatcher);
    }
    @Override public HttpServletMapping getHttpServletMapping() {
        HttpServletMapping m = mapping;
        return m != null ? m : new io.vidocq.jakartaee.foy.internal.dispatcher.ServletMappingImpl("", "", "", null);
    }
    public void setHttpServletMapping(HttpServletMapping mapping) { this.mapping = mapping; }
    private HttpServletMapping mapping;

    // ---- Unimplemented Servlet 6.1 features (future milestones) ----

    @Override public Cookie[] getCookies() {
        if (parsedCookies == null) {
            // Every Cookie field, not only the first: an HTTP/2 client may send one per cookie
            // (RFC 9113 section 8.2.3), and Chappe hands them over as separate fields (BUG-20261212-15).
            parsedCookies = CookieCodec.parseCookieFields(fromChappe(r -> List.copyOf(r.headers().all("Cookie"))))
                    .toArray(new Cookie[0]);
        }
        return parsedCookies.length == 0 ? null : parsedCookies;
    }
    @Override public String getRemoteUser() { return identity == null ? null : identity.name(); }
    @Override public boolean isUserInRole(String role) {
        var roles = servletContext instanceof VidocqServletContext v ? v.roleMapping()
                : io.vidocq.jakartaee.foy.internal.security.RoleMapping.EMPTY;
        return roles.isUserInRole(executingServletName(), identity, role);
    }
    @Override public Principal getUserPrincipal() { return identity == null ? null : identity.principal(); }
    private String urlSessionId;
    public void setUrlSessionId(String id) { this.urlSessionId = id; }

    /**
     * The session id sent by the client (section 7.1), read only through the effective tracking
     * modes. The session cookie wins when {@code COOKIE} is effective and the cookie is present
     * (as Tomcat: a {@code ;jsessionid=} in a link cannot override the session the browser
     * holds, which would ease session fixation); the {@code ;jsessionid=} path parameter is used
     * only without a session cookie and when {@code URL} is effective. A disabled mode's id is
     * ignored.
     */
    @Override public String getRequestedSessionId() {
        if (!requestedSessionIdResolved) {
            requestedSessionIdResolved = true;
            var modes = servletContext == null ? java.util.Set.<jakarta.servlet.SessionTrackingMode>of()
                    : servletContext.getEffectiveSessionTrackingModes();
            String fromCookie = modes.contains(jakarta.servlet.SessionTrackingMode.COOKIE)
                    ? extractSessionIdFromCookies() : null;
            if (fromCookie != null) {
                requestedSessionId = fromCookie;
            } else if (urlSessionId != null && modes.contains(jakarta.servlet.SessionTrackingMode.URL)) {
                requestedSessionId = urlSessionId;
                requestedSessionIdFromUrl = true;
            }
        }
        return requestedSessionId;
    }
    private boolean requestedSessionIdResolved;
    private boolean requestedSessionIdFromUrl;

    /**
     * The session id this request gave the client: that of a session it created, or the new id of
     * a {@code changeSessionId} it called. {@code null} while it gave none: the client then holds
     * the id it sent (BUG-20261206-106).
     */
    private String issuedSessionId;

    /**
     * Whether {@link #getSession} handed {@link #currentSession} out (to the application, or to
     * the container on its behalf); the access the container begins at the start of the request
     * ({@link #accessRequestedSession}) does not count.
     */
    private boolean sessionHandedOut;

    @Override public HttpSession getSession(boolean create) {
        HttpSessionImpl s = resolveSession(create);
        if (s != null) sessionHandedOut = true;
        return s;
    }

    /**
     * {@link #getSession}, without handing the session out. A session bound at the start of the
     * request whose id another request changed since (a login) before this one asked for it is not
     * reached any more: the id this request named is no longer valid, as after an invalidation
     * (BUG-20261206-106). A request that already held the session keeps it (as Tomcat). A session that ended to make
     * room while this request used it is not reached any more either, from the moment its end was claimed
     * (BUG-20261219-53).
     */
    private HttpSessionImpl resolveSession(boolean create) {
        if (currentSession != null && !currentSession.isGone()
                && (sessionHandedOut || currentSession.getId().equals(clientSessionId()))) {
            return currentSession;
        }
        if (sessionManager == null) {
            if (create) throw new IllegalStateException("no SessionManager bound");
            return null;
        }
        String id = getRequestedSessionId();
        // Only the requested session is looked up, and once: after it was invalidated in this
        // request, or its id changed by another request, only a new one can be bound.
        HttpSessionImpl existing = id == null || currentSession != null ? null : sessionManager.find(id);
        if (existing != null) {
            accessedSessions.add(existing);
            currentSession = existing;
            // Another request may have changed the id between the look-up and now, or a creation ended it.
            if (!existing.isGone() && existing.getId().equals(id)) return existing;
        }
        if (!create) return null;
        // In use by this request from the start; by an authenticated caller, no other creation at the session limit
        // can end it meanwhile. At the limit with no session to end, it throws TooManySessionsException (503 when
        // uncaught).
        HttpSessionImpl created = identity != null ? sessionManager.createForAuthenticatedRequest()
                : sessionManager.createForRequest();
        accessedSessions.add(created);
        currentSession = created;
        issuedSessionId = created.getId();
        return created;
    }
    @Override public HttpSession getSession() { return getSession(true); }
    /**
     * Section 7.3. Refused with {@link IllegalStateException}, as without a session, when the
     * session no longer carries the id this request's client holds ({@link #clientSessionId}):
     * another request changed it, and changing it again would hand this client the session under
     * an id the other request's client does not know (BUG-20261206-106).
     */
    @Override public String changeSessionId() {
        if (!(getSession(false) instanceof HttpSessionImpl s)) throw new IllegalStateException("no session");
        String id = sessionManager.changeSessionId(s, clientSessionId());
        issuedSessionId = id;
        return id;
    }

    /**
     * The session id the client of this request holds once it ends: the one this request issued
     * ({@code getSession} creating a session, {@code changeSessionId}), otherwise the one it sent.
     * A session whose id is another (changed by another request) is never named to this client,
     * neither in a cookie nor in a URL (BUG-20261206-106).
     */
    public String clientSessionId() {
        return issuedSessionId != null ? issuedSessionId : getRequestedSessionId();
    }

    /**
     * The id the session cookie must carry at the end of this request, or {@code null}: only a
     * request that created its session or changed its id sends one, and only while its session
     * is alive and still under that id. A request merely sharing the session object with the
     * request that changed its id is never sent the new id (BUG-20261206-106).
     */
    public String sessionIdToSend() {
        HttpSessionImpl s = currentSession;
        String issued = issuedSessionId;
        if (s == null || issued == null || s.isGone() || !issued.equals(s.getId())) return null;
        return issued.equals(getRequestedSessionId()) ? null : issued;
    }

    /**
     * The live session of this request for the container's own use (the identity cached by a
     * session-based login, URL rewriting), without handing it out: see {@link #resolveSession}.
     */
    public HttpSessionImpl sessionForContainer() {
        return resolveSession(false);
    }
    @Override public boolean isRequestedSessionIdValid() {
        String id = getRequestedSessionId();
        if (id == null || sessionManager == null) return false;
        if (currentSession != null) return !currentSession.isGone() && id.equals(currentSession.getId());
        return sessionManager.peek(id) != null;
    }
    @Override public boolean isRequestedSessionIdFromCookie() {
        return getRequestedSessionId() != null && !requestedSessionIdFromUrl;
    }
    @Override public boolean isRequestedSessionIdFromURL() {
        return getRequestedSessionId() != null && requestedSessionIdFromUrl;
    }

    private String extractSessionIdFromCookies() {
        Cookie[] cookies = getCookies();
        if (cookies == null) return null;
        String name = servletContext instanceof VidocqServletContext v
                ? v.sessionCookieConfigInternal().getName() : SessionManager.COOKIE_NAME;
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) return c.getValue();
        }
        return null;
    }

    /**
     * Section 7.6: "the session is considered to be accessed when a request that is part of the
     * session is first handled by the container". Called by the bridge once the request is set
     * up, before any filter or servlet runs: the session the client named (if valid) begins an
     * access now, whether or not the application calls {@code getSession}, so that the end of this
     * request becomes its last-accessed time and it cannot expire while the request runs. The
     * session is not handed out by this access ({@link #resolveSession}).
     */
    public void accessRequestedSession() {
        if (sessionManager != null && currentSession == null && getRequestedSessionId() != null) {
            resolveSession(false);
        }
    }

    /** Sessions this request began an access to; ended by {@link #endSessionAccess()}. */
    private final java.util.List<HttpSessionImpl> accessedSessions = new java.util.ArrayList<>(1);

    /**
     * End of request processing: ends the access of every session this request used, so that
     * its end becomes their last-accessed time and they may expire again. A request that ends
     * authenticated, whatever authenticated it (a container mechanism or a
     * {@code RequestAuthentication} such as Jakarta Security's), or whose session the installed
     * {@code RequestAuthentication} says {@linkplain RequestAuthentication#holdsLogin holds a
     * login}, first marks its live session: it then never makes room for another at the live
     * session limit (BUG-20261206-110). A logout removes the mark. The mark names the caller, the
     * request's or the one the {@code RequestAuthentication} says the session holds: the sessions of
     * one caller are bounded (BUG-20261214-16).
     */
    public void endSessionAccess() {
        try {
            HttpSessionImpl own = currentSession;
            if (own != null && !own.isGone()) {
                if (identity != null) own.markAuthenticated(identity.name());
                else if (runtimeHoldsLogin(own)) own.markAuthenticated(runtimeLoginCaller(own));
            }
        } finally {
            // Whatever happened above, the accesses end: a session left in use never expires nor makes room.
            for (HttpSessionImpl s : accessedSessions) s.endAccess();
            accessedSessions.clear();
        }
    }

    /**
     * The caller whose login the installed {@code RequestAuthentication} says {@code session} holds; {@code null} when
     * it does not tell or fails: the session is then counted for no caller.
     */
    private String runtimeLoginCaller(HttpSessionImpl session) {
        if (!(servletContext instanceof VidocqServletContext v)) return null;
        RequestAuthentication hook = v.security().settings().requestAuthentication();
        if (hook == null) return null;
        try {
            return hook.loginCaller(session);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "the request authentication runtime failed to name a login", e);
            return null;
        }
    }

    /**
     * The installed {@code RequestAuthentication} answered this request itself (a FORM login that redirects): when it
     * says the session of the request holds its login, that session is used by a caller from now on, and never makes
     * room while this request still runs, before its end marks the login (BUG-20261219-53).
     */
    public void protectSessionHoldingALogin() {
        HttpSessionImpl session = sessionForContainer();
        if (session != null && runtimeHoldsLogin(session)) session.useByCaller();
    }

    /** Asks the installed {@code RequestAuthentication}; one that fails counts as no login, and ends nothing. */
    private boolean runtimeHoldsLogin(HttpSessionImpl session) {
        if (!(servletContext instanceof VidocqServletContext v)) return false;
        RequestAuthentication hook = v.security().settings().requestAuthentication();
        if (hook == null) return false;
        try {
            return hook.holdsLogin(session);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "the request authentication runtime failed to tell a login", e);
            return false;
        }
    }

    /**
     * Section 13.3: an established identity answers {@code true}; otherwise the configured
     * mechanism authenticates the request or produces its challenge (BASIC 401, FORM forward to
     * the login page) and {@code false} is returned.
     */
    @Override public boolean authenticate(jakarta.servlet.http.HttpServletResponse response)
            throws IOException, ServletException {
        if (identity != null) return true;
        if (response.isCommitted()) throw new IllegalStateException("the response is already committed");
        var hook = security().settings().requestAuthentication();
        if (hook != null) {
            // The runtime that took over authentication decides; whoever stays anonymous is not authenticated.
            if (hook.validateRequest(this, response, true) instanceof
                    io.vidocq.jakartaee.foy.spi.security.RequestAuthentication.Outcome.Authenticated(var who, var type)) {
                bindIdentity(who, type);
            }
            return identity != null;
        }
        var mechanism = security().authenticator();
        var found = mechanism.authenticate(this);
        if (found.isPresent()) {
            bindIdentity(found.get(), mechanism.authType());
            return true;
        }
        mechanism.challenge(this, response);
        return false;
    }

    /**
     * Validates the credentials against the identity store of the configured mechanism. The auth
     * type is the mechanism's; a session-based mechanism (FORM) keeps the identity in the session,
     * and an existing session gets a new id. Neither the user name nor the password is echoed.
     */
    @Override public void login(String username, String password) throws ServletException {
        if (identity != null) throw new ServletException("an identity is already established for this request");
        var security = security();
        if (security.settings().requestAuthentication() != null) {
            throw new ServletException("login is not supported: a request authentication runtime is installed");
        }
        var mechanism = security.authenticator();
        if (!mechanism.supportsPasswordLogin()) {
            throw new ServletException("the configured authentication mechanism does not support username/password login");
        }
        Identity found = CredentialCheck.validate(security.settings().identityStore(), username,
                password == null ? null : password.toCharArray(), this, mechanism.authType()).orElse(null);
        if (found == null) throw new ServletException("login failed");
        security.loggedIn(this, found, mechanism.authType());
    }

    /** Clears the identity of this request and the one cached in its session; the session stays. */
    @Override public void logout() { security().loggedOut(this); }

    private WebSecurity security() {
        return servletContext instanceof VidocqServletContext v ? v.security()
                : WebSecurity.permitAll(SecuritySettings.DEFAULTS);
    }

    // ---- Multipart (Servlet 6.1 section 3.2) ----

    private List<PartImpl> parsedParts;
    /** The failure of the one parse attempt, rethrown by every later getParts()/getPart(). */
    private Exception partsFailure;
    /** Written on the thread that parses (possibly an async one), closed by the pipeline thread. */
    private volatile PartStorage partStorage;
    /** The request is over: its parts are gone and no new storage may be created. */
    private volatile boolean partsReleased;

    @Override public Collection<Part> getParts() throws IOException, ServletException {
        return new ArrayList<>(parts());
    }

    @Override public Part getPart(String name) throws IOException, ServletException {
        for (PartImpl p : parts()) if (p.getName().equals(name)) return p;
        return null;
    }

    /**
     * Parses the parts once, through the tracked body. Checked in this order: the request not over
     * yet, the media type ({@link ServletException}), the executing servlet's multipart
     * configuration, then the body not already taken by getInputStream()/getReader() (all but the
     * media type {@link IllegalStateException}). A parse failure (a limit:
     * {@link MultipartLimitException}; malformed or I/O, the container's body cap included:
     * {@link IOException}) is cached and rethrown as is: the body is never read twice. After a
     * successful parse the rest of the body (the epilogue) is read to its end, within the same
     * body caps, so the trailer fields of a chunked body are ready.
     */
    private List<PartImpl> parts() throws IOException, ServletException {
        if (partsReleased) throw new IllegalStateException("the request is over: its parts were deleted");
        if (parsedParts != null) return parsedParts;
        if (partsFailure != null) throw rethrowParts(partsFailure);
        if (!isMultipart()) {
            throw new ServletException("not a multipart/form-data request (Content-Type: "
                    + ControlCharacters.escape(getContentType()) + ")");
        }
        MultipartConfigElement config = multipartConfig();
        if (config == null) {
            throw new IllegalStateException("no @MultipartConfig or <multipart-config> for servlet "
                    + executingServletName());
        }
        if (inputStream != null || reader != null) {
            throw new IllegalStateException("the request body was already read through getInputStream() or getReader()");
        }
        try {
            parsedParts = List.copyOf(parseParts(config));
        } catch (IOException | RuntimeException e) {
            partsFailure = e;
            bodyConsumedByContainer = true;
            throw e;
        }
        if (parsedParams != null) {
            try {
                mergePartFields();
            } catch (IOException | RuntimeException _) {
                // The parse succeeded and stays so: getParts()/getPart() keep returning the parts.
                // The fields stay out of the parameters for good, as when the first getParameter*
                // call cannot read them.
                paramsBodyFailed = true;
                partFieldsMerged = true;
            }
        }
        return parsedParts;
    }

    /** Parses the multipart body with {@code config}, then reads its epilogue to the end. */
    private List<PartImpl> parseParts(MultipartConfigElement config) throws IOException {
        String boundary = MultipartParser.extractBoundary(getContentType());
        if (boundary == null) throw new MalformedMultipartException("missing or invalid multipart boundary");
        long declared = getContentLengthLong();
        if (config.getMaxRequestSize() >= 0 && declared > config.getMaxRequestSize()) {
            throw new MultipartLimitException("the request (" + declared + " bytes) exceeds maxRequestSize ("
                    + config.getMaxRequestSize() + " bytes)");
        }
        var storage = new PartStorage(PartStorage.resolveLocation(config.getLocation(), contextTempDir()));
        partStorage = storage;
        // Both volatile: either releaseParts() sees this storage, or this thread sees the flag.
        if (partsReleased) {
            storage.close();
            throw new IllegalStateException("the request is over: its parts were deleted");
        }
        ServletInputStreamImpl body = containerBody();
        List<PartImpl> parts = MultipartParser.parse(body, boundary,
                MultipartParser.Limits.of(config, limits()), storage);
        try {
            body.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException | RuntimeException e) {
            storage.close();
            throw e;
        }
        return parts;
    }

    /** The cached parameters already hold the fields of {@link #parsedParts}. */
    private boolean partFieldsMerged;

    /**
     * Section 3.2: the parameters cached before getParts() ran (a PUT, a request whose body was
     * not parsed) gain the fields, after the query string. A new map is published: one handed out
     * earlier never changes under its reader. Attempted once: a failure leaves the fields out for
     * good, and a body failure already reported through getParameter*() is never healed.
     */
    private void mergePartFields() throws IOException {
        var current = parsedParams;
        if (partFieldsMerged || paramsBodyFailed || current == null) return;
        var merged = new java.util.LinkedHashMap<String, List<String>>();
        int values = 0;
        for (var e : current.entrySet()) {
            merged.put(e.getKey(), new ArrayList<>(e.getValue()));
            values += e.getValue().size();
        }
        appendPartFields(merged, new ParameterCount(limits().maxParameterCount(), values));
        // The plain flag before the volatile publish: a reader that sees the map sees the flag.
        partFieldsMerged = true;
        parsedParams = merged;
    }

    /**
     * Appends to {@code out} the value of every part without a file name, in part order. The fields
     * are read whole into memory, so their total size is checked against
     * {@link RequestLimits#maxFormBodySize()} before any of them is read, and each one is counted
     * against {@link RequestLimits#maxParameterCount()} before it is read. {@code out} changes only
     * once every field was read.
     *
     * @throws IllegalStateException when the fields exceed maxFormBodySize, as an oversized form body
     * @throws TooManyParametersException when the fields take the parameter count over its limit
     */
    private void appendPartFields(Map<String, List<String>> out, ParameterCount count) throws IOException {
        long cap = limits().maxFormBodySize();
        if (cap >= 0) {
            long total = 0;
            for (PartImpl p : parsedParts) {
                if (p.getSubmittedFileName() != null) continue;
                total += p.getSize();
                if (total > cap) {
                    throw new IllegalStateException("the multipart form fields exceed maxFormBodySize ("
                            + cap + " bytes)");
                }
            }
        }
        Charset fallback = fieldFallbackCharset();
        var fields = new java.util.LinkedHashMap<String, List<String>>();
        for (PartImpl p : parsedParts) {
            if (p.getSubmittedFileName() != null) continue;
            count.add();
            fields.computeIfAbsent(p.getName(), _ -> new ArrayList<>(1)).add(p.text(p.charset(fallback)));
        }
        fields.forEach((k, v) -> out.computeIfAbsent(k, _ -> new ArrayList<>()).addAll(v));
    }

    /**
     * The charset of a field whose part declares none: the request encoding (setCharacterEncoding,
     * the Content-Type charset, request-character-encoding), else the {@code _charset_} field
     * (RFC 7578 section 4.6), else ISO-8859-1 (section 3.12).
     */
    private Charset fieldFallbackCharset() throws IOException {
        String encoding = getCharacterEncoding();
        if (encoding != null) {
            try {
                return Charset.forName(encoding);
            } catch (RuntimeException _) {
                // an unknown name: the next source applies
            }
        }
        PartImpl field = charsetField();
        if (field != null) {
            try {
                return Charset.forName(field.text(StandardCharsets.US_ASCII).trim());
            } catch (RuntimeException _) {
                // an unknown name: ISO-8859-1 applies
            }
        }
        return StandardCharsets.ISO_8859_1;
    }

    /** The first {@code _charset_} field (not a file) among the parsed parts, or {@code null}. */
    private PartImpl charsetField() {
        for (PartImpl p : parsedParts) {
            if ("_charset_".equals(p.getName()) && p.getSubmittedFileName() == null) return p;
        }
        return null;
    }

    private static RuntimeException rethrowParts(Exception failure) throws IOException {
        if (failure instanceof IOException io) throw io;
        if (failure instanceof RuntimeException runtime) throw runtime;
        throw new IllegalStateException(failure);
    }

    private boolean isMultipart() {
        return "multipart/form-data".equalsIgnoreCase(mediaType());
    }

    /** The multipart configuration of the servlet executing on the calling thread (section 3.2), or null. */
    private MultipartConfigElement multipartConfig() {
        return servletContext instanceof VidocqServletContext v ? v.multipartConfig(executingServletName()) : null;
    }

    private java.io.File contextTempDir() {
        return servletContext.getAttribute(ServletContext.TEMPDIR) instanceof java.io.File f ? f : null;
    }

    /**
     * The request is over (asynchronous processing included): the container's temporary part files
     * are deleted; files the application wrote with {@code Part.write} stay. From now on
     * getParts()/getPart() throw {@link IllegalStateException}. Idempotent.
     */
    void releaseParts() {
        partsReleased = true;
        var storage = partStorage;
        if (storage != null) storage.close();
    }

    // Server push is not supported: chappe emits no PUSH_PROMISE frame, and push is deprecated in
    // Servlet 6.1 in favour of 103 Early Hints. The inherited newPushBuilder answers null, the
    // contract for "push unavailable" (HTTP/1.x, push disabled by the peer, or no support in the
    // container).

    /** The handler of an upgrade requested by the application, or {@code null}. */
    private volatile HttpUpgradeHandler upgradeHandler;

    /**
     * Servlet 6.1 section 2.3.3.5: instantiates the handler through the context's component factory
     * (never by reflection here) and marks the request upgraded. Once the servlet and its filters
     * returned, the bridge sends the status and headers the application set (typically 101) instead
     * of the response, discards any body written, and calls {@link HttpUpgradeHandler#init} with a
     * {@link WebConnectionImpl}.
     *
     * @throws IOException over HTTP/2 or HTTP/1.0, where the HTTP/1.1 Upgrade mechanism does not exist
     * @throws ServletException when the handler cannot be instantiated
     * @throws IllegalStateException when the request is already upgraded, async-started, outside
     *         the REQUEST dispatch the bridge reads the handler from (an async dispatch or an error
     *         page, for example), or its response already committed
     */
    @Override public <T extends HttpUpgradeHandler> T upgrade(Class<T> handlerClass)
            throws IOException, jakarta.servlet.ServletException {
        java.util.Objects.requireNonNull(handlerClass, "handlerClass");
        if (version() != io.vidocq.transport.chappe.api.HttpVersion.HTTP_1_1) {
            throw new IOException("HTTP upgrade is not supported over " + getProtocol());
        }
        if (upgradeHandler != null) throw new IllegalStateException("the request is already upgraded");
        // An async request keeps the HTTP lifecycle (its cycles, its body pump): it cannot also leave it.
        if (isAsyncStarted()) throw new IllegalStateException("upgrade() after startAsync()");
        // A whitelist: only the REQUEST dispatch the bridge reads the handler from may leave HTTP. An
        // async dispatch, an error page or any later dispatch belongs to a cycle the container ends itself.
        if (!upgradable) throw new IllegalStateException("upgrade() outside the request dispatch");
        var response = boundResponse instanceof HttpServletResponseImpl impl ? impl : null;
        if (response != null && response.isCommitted()) {
            throw new IllegalStateException("the response is already committed");
        }
        // The handler belongs to the application of the current dispatch (a cross-context target's own).
        ServletContext context = currentContext();
        var factory = context instanceof VidocqServletContext v
                ? v.componentFactory()
                : io.vidocq.jakartaee.foy.internal.gen.RegistryComponentFactory.forClassLoader(handlerClass.getClassLoader());
        T handler;
        try {
            handler = factory.newInstance(handlerClass);
        } catch (jakarta.servlet.ServletException e) {
            throw e;
        } catch (RuntimeException | LinkageError e) {
            throw new jakarta.servlet.ServletException("cannot instantiate " + handlerClass.getName(), e);
        }
        // From now on the body is discarded and the response never commits (the upgrade head is sent instead).
        if (response != null) response.discardForUpgrade();
        upgradeContext.set(context);
        upgradeHandler = handler;
        return handler;
    }

    /** The handler of the upgrade the application requested, or {@code null}. */
    HttpUpgradeHandler upgradeHandler() { return upgradeHandler; }

    /** The context of the dispatch that called {@code upgrade()}: the upgrade handler's application. */
    private final AtomicReference<ServletContext> upgradeContext = new AtomicReference<>();

    /** The context the upgrade handler belongs to (the request's own until {@code upgrade()} is called). */
    ServletContext upgradeContext() {
        ServletContext c = upgradeContext.get();
        return c != null ? c : servletContext;
    }

    /**
     * The application class loader of the upgrade handler, for {@code init}, {@code destroy} and the
     * upgraded connection's callbacks; {@code null} when the deployment named none.
     */
    ClassLoader applicationClassLoader() { return ContextLoaderScope.applicationLoaderOf(upgradeContext()); }

    /**
     * The servlet context of the dispatch running now ({@link ChappeServletBridge#invoke}): a
     * cross-context target's own context while it runs, the request's otherwise. The async cycles,
     * the listener callbacks and the upgrade the target opens belong to that application.
     */
    private final AtomicReference<ServletContext> dispatchContext = new AtomicReference<>();

    /** A dispatch into {@code context} starts; answers the context to give back to {@link #leaveContext}. */
    ServletContext enterContext(ServletContext context) {
        return dispatchContext.getAndSet(context);
    }

    /** The dispatch started by {@link #enterContext} returned. */
    void leaveContext(ServletContext previous) { dispatchContext.set(previous); }

    /** The servlet context of the dispatch running now, the request's own outside any dispatch. */
    ServletContext currentContext() {
        ServletContext c = dispatchContext.get();
        return c != null ? c : servletContext;
    }
    private io.vidocq.jakartaee.foy.internal.async.AsyncContextImpl asyncContext;
    private jakarta.servlet.http.HttpServletResponse boundResponse;

    public void bindResponse(jakarta.servlet.http.HttpServletResponse res) {
        this.boundResponse = res;
        // Lets the response rebuild an absolute URL for sendRedirect(path).
        if (res instanceof HttpServletResponseImpl impl) impl.bindRequest(this);
    }
    public io.vidocq.jakartaee.foy.internal.async.AsyncContextImpl asyncContextInternal() { return asyncContext; }

    /**
     * Whether this request opened an async cycle: a thread of that cycle, or of the application's own,
     * may then outlive the request and still read it ({@link #keepOwnCopy()}).
     */
    private volatile boolean asyncOpened;
    /**
     * The cycle that ended with an ASYNC dispatch, kept until the dispatched target either opens a
     * new cycle ({@code onStartAsync} on its listeners) or returns (the bridge ends it).
     */
    private io.vidocq.jakartaee.foy.internal.async.AsyncContextImpl previousAsyncContext;

    /** Resets async state, used by the bridge between two async dispatches so
     *  startAsync in a redispatched servlet creates a new context. */
    public void clearAsyncContext() {
        this.previousAsyncContext = asyncContext;
        this.asyncContext = null;
    }

    private boolean asyncSupported = true;
    /** Fixed if the chain (servlet + filters) supports async — propagated by the bridge. */
    public void setAsyncSupported(boolean v) { this.asyncSupported = v; }

    @Override public AsyncContext startAsync() {
        if (boundResponse == null) throw new IllegalStateException("response not bound");
        return startAsync(this, boundResponse);
    }
    @Override public AsyncContext startAsync(jakarta.servlet.ServletRequest req, ServletResponse res) {
        // Servlet 6.1 §2.3.3.1: startAsync must throw IllegalStateException if the request
        // is not eligible (a servlet or filter of the chain with asyncSupported=false).
        if (!asyncSupported) {
            throw new IllegalStateException(
                    "async not supported on this servlet/filter chain");
        }
        // The bridge drives async cycles before the error handling: a cycle opened by an error page
        // would never run (BUG-20261013-04).
        if (dispatcherType == DispatcherType.ERROR) throw new IllegalStateException("startAsync() in an error page");
        // §2.3.3.1: startAsync must throw ISE if an async cycle is already in place on
        // this request (completed OR dispatched OR in progress). The bridge resets it
        // explicitly through clearAsyncContext() before an ASYNC re-invocation.
        if (asyncContext != null) {
            throw new IllegalStateException("async already started on this request");
        }
        // An upgraded request leaves the HTTP lifecycle when service() returns: it cannot also
        // start an async cycle (mirror of upgrade() refusing an async-started request).
        if (upgradeHandler != null) throw new IllegalStateException("startAsync() after upgrade()");
        boolean original = this.equals(req) && java.util.Objects.equals(boundResponse, res);
        // The cycle belongs to the application of the current dispatch (a cross-context target's own):
        // its start() runnables and its listeners use that loader.
        ServletContext context = currentContext();
        var started = new io.vidocq.jakartaee.foy.internal.async.AsyncContextImpl(req, res, context, original);
        this.asyncContext = started;
        asyncOpened = true;
        // Section 13.3: threads outside the dispatch (AsyncContext.start) resolve role refs against
        // the servlet executing now, whatever the dispatch thread does afterwards.
        ServletScope scope = servletScope;
        asyncServletName = scope == null ? null : scope.servletName();
        // A new cycle may write the response from any thread again; a write failing because the
        // client is gone fails the cycle (onError).
        if (boundResponse instanceof HttpServletResponseImpl impl) impl.openOutput(started::fail);
        // Section 2.3.3.3: startAsync after an ASYNC dispatch fires onStartAsync on the previous
        // cycle's listeners, which are not carried over.
        var previous = previousAsyncContext;
        previousAsyncContext = null;
        if (previous != null) previous.handOverTo(started);
        return started;
    }
    @Override public boolean isAsyncStarted() {
        // §2.3.3.3: true while the servlet (or its dispatch) is still running —
        // stays true after a complete() during the rest of service(). The flag turns
        // false as soon as a dispatch is scheduled (the original request gives way
        // to the redispatched servlet, see TCK asyncStartedTest4).
        // Once the container completed a timed-out or failed cycle (error dispatch), async is over.
        return asyncContext != null && !asyncContext.hasDispatch() && !asyncContext.containerCompleted();
    }
    @Override public boolean isAsyncSupported() { return asyncSupported; }
    @Override public AsyncContext getAsyncContext() {
        if (asyncContext == null) throw new IllegalStateException("no async context");
        return asyncContext;
    }
    /**
     * The connection as Chappe describes it. The connection id is Chappe's connection id, unique
     * for the lifetime of the JVM and shared by every request of the connection. A {@code Request}
     * that carries none falls back to the pair of socket addresses, which a later connection may
     * reuse. The protocol is the ALPN identifier ({@code http/1.0}, {@code http/1.1}, {@code h2}
     * over TLS, {@code h2c} in clear text); TLS is what the connection carries a session of
     * ({@code Request.tls()}), whatever {@code isSecure()} answers for the request. {@code getProtocolConnectionId()} is {@code ""}, which
     * is correct for HTTP/1.x and HTTP/2 alike.
     */
    @Override public ServletConnection getServletConnection() {
        var remote = remoteAddress();
        var local = localAddress();
        var connectionId = fromChappe(Request::connectionId);
        String id = connectionId.isPresent() ? Long.toString(connectionId.getAsLong())
                : endpoint(remote) + "-" + endpoint(local);
        // The connection, not the request: behind a proxy that ended TLS the request is secure and its last
        // hop is not (ServletConnection.isSecure).
        boolean encrypted = fromChappe(r -> r.tls().isPresent());
        String protocol = switch (version()) {
            case HTTP_1_0 -> "http/1.0";
            case HTTP_1_1 -> "http/1.1";
            case HTTP_2 -> encrypted ? "h2" : "h2c";
        };
        return new Connection(id, protocol, encrypted);
    }

    private static String endpoint(java.net.InetSocketAddress a) {
        if (a == null) return "?";
        String host = a.getAddress() != null ? a.getAddress().getHostAddress() : a.getHostString();
        return host + ":" + a.getPort();
    }

    /** Immutable {@link ServletConnection} snapshot. */
    private record Connection(String id, String protocol, boolean secure) implements ServletConnection {
        @Override public String getConnectionId() { return id; }
        @Override public String getProtocol() { return protocol; }
        @Override public String getProtocolConnectionId() { return ""; }
        @Override public boolean isSecure() { return secure; }
    }
}
