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
package io.vidocq.chappe.api;

import java.net.InetAddress;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.vidocq.chappe.api.internal.HeaderFields;

/**
 * HTTP filter (middleware) — transforms a {@link Handler} into another.
 * <p>
 * Filters compose naturally:
 * <pre>{@code
 * Filter logging = next -> request -> {
 *     System.out.println(request.method() + " " + request.path());
 *     return next.handle(request);
 * };
 *
 * Filter auth = next -> request -> {
 *     if (request.header("Authorization").isEmpty()) {
 *         return Response.of(StatusCode.UNAUTHORIZED);
 *     }
 *     return next.handle(request);
 * };
 *
 * // Compose: logging runs before auth
 * Handler secured = logging.andThen(auth).apply(myHandler);
 * }</pre>
 *
 * <h2>Helpers</h2>
 * <ul>
 *   <li>{@link #addHeader(String, String)} — injects a header on every response.</li>
 *   <li>{@link #addHeaderIf(BooleanSupplier, String, String)} — conditional header.</li>
 *   <li>{@link #addHeaderIfEnv(String, String, String, String)} — header based on environment variable.</li>
 * </ul>
 * The header helpers keep a {@link WebSocketUpgrade} or a {@link ConnectionUpgrade} an upgrade: the header reaches its
 * {@code 101}, except one the upgrade drops (for a WebSocket, the ones Chappe writes itself). {@link #gzip()} leaves an
 * upgrade as it is. They leave a {@link GrpcDispatch} or a {@link GrpcWebDispatch} as it is too, without the header:
 * the gRPC call writes its own response. A filter of your own that rebuilds a response must do the same, or the
 * connection is not handed over, nor the call dispatched: the transport recognises these responses by their type.
 */
@FunctionalInterface
public interface Filter {

    /**
     * Named system logger used by the default {@link #accessLog()} sink — {@code io.vidocq.chappe.access}.
     * Configure it through {@code java.util.logging} (or any {@link System.LoggerFinder}) to redirect
     * the access log elsewhere. For the historical "stdout captured by Docker/Portainer" behaviour,
     * use {@code accessLog(System.out::println)} explicitly.
     */
    System.Logger ACCESS_LOG = System.getLogger("io.vidocq.chappe.access");

    /**
     * Wraps the handler {@code next} with additional behaviour.
     *
     * @param next the next handler in the chain
     * @return a new decorated handler
     */
    Handler apply(Handler next);

    /**
     * Composes this filter with another: {@code this} runs before {@code after}.
     *
     * @param after the filter to apply after this one
     * @return a composed filter
     */
    default Filter andThen(Filter after) {
        return next -> this.apply(after.apply(next));
    }

    /**
     * Filter that adds a header to every response, unconditionally.
     *
     * @param name  header name
     * @param value header value
     * @return filter that injects the header
     */
    static Filter addHeader(String name, String value) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        return addHeaderIf(() -> true, name, value);
    }

    /**
     * Filter that adds a header if {@code predicate} returns {@code true}.
     * The predicate is re-evaluated for every request.
     *
     * @param predicate add condition (evaluated per-request)
     * @param name      header name
     * @param value     header value
     * @return filter that conditionally injects the header
     */
    static Filter addHeaderIf(BooleanSupplier predicate, String name, String value) {
        Objects.requireNonNull(predicate, "predicate");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        HeaderFields.requireValid("header", name, value); // fail at configuration time (CHAPPE-008)
        return next -> request -> {
            Response r = next.handle(request);
            if (!predicate.getAsBoolean()) return r;
            Headers.Builder hb = Headers.builder();
            for (Headers.Entry e : r.headers()) {
                hb.add(e.name(), e.value());
            }
            hb.add(name, value);
            return withHeaders(r, hb.build(), r.body());
        };
    }

    /**
     * Filter that adds a header if the environment variable {@code envVar}
     * has the value {@code expectedValue} (strict case-sensitive comparison).
     *
     * @param envVar        name of the environment variable to inspect
     * @param expectedValue expected value (the variable must be strictly equal)
     * @param name          name of the header to add
     * @param value         value of the header to add
     * @return filter conditional on the environment
     */
    static Filter addHeaderIfEnv(String envVar, String expectedValue, String name, String value) {
        Objects.requireNonNull(envVar, "envVar");
        Objects.requireNonNull(expectedValue, "expectedValue");
        return addHeaderIf(() -> expectedValue.equals(System.getenv(envVar)), name, value);
    }

    /** Default threshold below which on-the-fly compression is not applied. */
    int GZIP_DEFAULT_THRESHOLD = 1024;

    /**
     * On-the-fly {@code Content-Encoding: gzip} compression filter, negotiated
     * via {@code Accept-Encoding}. Default threshold: {@value #GZIP_DEFAULT_THRESHOLD} bytes.
     * <p>
     * The body is compressed as the server sends it, a buffer at a time: a large or endless body is never held
     * whole in memory. A compressed response has no {@code Content-Length}: over HTTP/1.1 it is sent chunked, over
     * HTTP/1.0 the end of the connection delimits it. An HTTP/1.0 request that asks to keep its connection is
     * therefore not compressed: HTTP/1.0 has no chunked encoding.
     * What the body has produced so far is flushed when it has nothing more to give at once, so a slow stream
     * reaches the client as it comes. A {@code text/event-stream} is still never compressed: its events reach
     * the client as they are written, byte for byte.
     * <p>
     * A strong {@code ETag} of a compressed response is made weak ({@code W/"…"}): it named the uncompressed bytes.
     * {@code Vary: Accept-Encoding} is added unless the response already varies on it. A {@code 304} that stands for a
     * compressed {@code 200} gets the same weak {@code ETag} and {@code Vary} (RFC 9110 §15.4.5): one whose client
     * gave back the weak form of its tag in {@code If-None-Match}, or, without a strong tag to tell, any {@code 304}
     * the filter could have compressed the {@code 200} of.
     */
    static Filter gzip() {
        return gzip(GZIP_DEFAULT_THRESHOLD);
    }

    /**
     * Variant of {@link #gzip()} with a configurable threshold.
     * Responses whose declared size is strictly below the threshold
     * are not compressed (overhead not worthwhile).
     */
    static Filter gzip(int threshold) {
        return next -> request -> {
            String acceptEnc = request.header("Accept-Encoding").orElse(null);
            Response r = next.handle(request);
            if (isUpgrade(r) || keepsAnHttp10Connection(request)) return r;
            return gzipIfWanted(request, acceptEnc, r, threshold);
        };
    }

    /**
     * Whether {@code r} hands its connection over once its head is written: an upgrade has no body to compress, and
     * the transport recognises it by its type.
     */
    private static boolean isUpgrade(Response r) {
        return r instanceof WebSocketUpgrade || r instanceof ConnectionUpgrade;
    }

    /** {@code r} compressed by {@link #gzip(int)}, or its {@code 304} marked as one, when it should be; else {@code r}. */
    private static Response gzipIfWanted(Request request, String acceptEncoding, Response r, int threshold) {
        if (StatusCode.NOT_MODIFIED.equals(r.status())) {
            return standsForAGzipped(request, acceptEncoding, r) ? gzippedNotModified(r) : r;
        }
        return shouldGzip(acceptEncoding, r, threshold) ? gzipped(r) : r;
    }

    /**
     * Whether the {@code 304} {@code r} stands for a {@code 200} that {@link #gzip(int)} compressed: the filter could
     * have, and the client gave back the weak form of its strong {@code ETag}, the tag of the compressed {@code 200};
     * with no strong tag or no {@code If-None-Match} to tell, whenever the filter could have. Its {@code ETag} stayed
     * strong and it had no {@code Vary}, so a cache could not match it with its stored response (RFC 9111 §4.3.4,
     * BUG-20261211-17).
     */
    private static boolean standsForAGzipped(Request request, String acceptEncoding, Response r) {
        if (!mayBeGzipped(acceptEncoding, r)) return false;
        String type = r.headers().firstOrNull("Content-Type");
        if (type != null && !isCompressible(type)) return false;
        String etag = r.headers().firstOrNull("ETag");
        List<String> ifNoneMatch = request.headers().all("If-None-Match");
        if (etag == null || isWeak(etag) || ifNoneMatch.isEmpty()) return true;
        String weak = weak(etag);
        for (String line : ifNoneMatch) {
            for (String element : line.split(",", -1)) {
                if (element.strip().equals(weak)) return true;
            }
        }
        return false;
    }

    /** The {@code 304} of a compressed {@code 200}: its {@code ETag} made weak and {@code Vary} added, as for the 200. */
    private static Response gzippedNotModified(Response r) {
        return withHeaders(r, gzipHeaders(r).build(), r.body());
    }

    /**
     * The headers of {@code r} once compressed: {@code Content-Length} dropped, a strong {@code ETag} made weak, and
     * {@code Vary: Accept-Encoding} added unless a {@code Vary} of the response already names it, or {@code *}.
     */
    private static Headers.Builder gzipHeaders(Response r) {
        Headers.Builder hb = Headers.builder();
        boolean varies = false;
        for (Headers.Entry e : r.headers()) {
            varies |= copyForGzip(e, hb);
        }
        if (!varies) hb.add("Vary", "Accept-Encoding");
        return hb;
    }

    private static boolean isWeak(String etag) {
        return etag.startsWith("W/");
    }

    private static String weak(String etag) {
        return "W/" + etag;
    }

    /**
     * Whether the request is HTTP/1.0 and asks to keep its connection: a compressed body has no length, and HTTP/1.0
     * has no chunked encoding to delimit it, so the response is sent as it is, with its length (BUG-20261210-4).
     * Without keep-alive, the end of the connection delimits the compressed body.
     */
    private static boolean keepsAnHttp10Connection(Request request) {
        return request.version() == HttpVersion.HTTP_1_0
                && listHolds(request.header("Connection").orElse(""), "keep-alive");
    }

    /** Whether an element of the comma-separated list {@code value} is {@code token}, ignoring case and spaces. */
    private static boolean listHolds(String value, String token) {
        for (String element : value.split(",", -1)) {
            if (element.strip().equalsIgnoreCase(token)) return true;
        }
        return false;
    }

    /**
     * Whether {@link #gzip(int)} compresses the response: the client accepts gzip, the response is
     * not encoded yet, does not forbid transformations, has a compressible type and is not known
     * to be below the threshold.
     */
    private static boolean shouldGzip(String acceptEncoding, Response r, int threshold) {
        if (!mayBeGzipped(acceptEncoding, r)) return false;
        if (!isCompressible(r.headers().firstOrNull("Content-Type"))) return false;
        long len = r.body().contentLength();
        return len < 0 || len >= threshold;
    }

    /** Whether the client accepts gzip, and the response is not encoded yet and does not forbid transformations. */
    private static boolean mayBeGzipped(String acceptEncoding, Response r) {
        if (!AcceptEncoding.accepts(acceptEncoding, "gzip")) return false;
        if (r.headers().contains("Content-Encoding")) return false;
        String cc = r.headers().firstOrNull("Cache-Control");
        return cc == null || !cc.toLowerCase(Locale.ROOT).contains("no-transform");
    }

    /**
     * The response with its body gzipped as the server sends it, without {@code Content-Length}, with {@code
     * Content-Encoding} and {@code Vary}. Nothing of the body is read here: a large or endless body is compressed a
     * buffer at a time, never held whole (BUG-20261210-4).
     * <p>
     * A strong {@code ETag} is made weak: it names the bytes of the uncompressed body, and the compressed ones differ
     * (RFC 9110 §8.8.1). {@code Vary: Accept-Encoding} is added unless a {@code Vary} of the response already names it,
     * or {@code *} (BUG-20261210-71).
     */
    private static Response gzipped(Response r) {
        Headers.Builder hb = gzipHeaders(r);
        hb.add("Content-Encoding", "gzip");
        return withHeaders(r, hb.build(), new GzipBody(r.body()));
    }

    /**
     * Copies a header of a response that is compressed into {@code hb}: {@code Content-Length} is dropped, a strong
     * {@code ETag} made weak.
     *
     * @return whether it is a {@code Vary} that names {@code Accept-Encoding} or {@code *}
     */
    private static boolean copyForGzip(Headers.Entry e, Headers.Builder hb) {
        String name = e.name();
        String value = e.value();
        if (name.equalsIgnoreCase("Content-Length")) return false;
        if (name.equalsIgnoreCase("ETag") && !isWeak(value)) {
            hb.add(name, weak(value));
            return false;
        }
        hb.add(name, value);
        return name.equalsIgnoreCase("Vary") && (listHolds(value, "accept-encoding") || listHolds(value, "*"));
    }

    /** Apache date format: {@code [day/Mon/yyyy:HH:mm:ss +0000]}. */
    DateTimeFormatter ACCESS_LOG_DATE = DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss xx", Locale.ROOT);

    /**
     * Access log filter in extended Apache Combined Log Format (CLF).
     * <p>
     * Each line is emitted at {@link System.Logger.Level#INFO INFO} on the named logger
     * {@link #ACCESS_LOG io.vidocq.chappe.access}:
     * <pre>
     * 127.0.0.1 - yann.blazart@gmail.com [09/May/2026:18:50:54 +0000] "GET /a.png HTTP/1.1" 200 877719 12ms
     * </pre>
     * For the cloud-native "stdout captured by Docker/Portainer" convention, use
     * {@code accessLog(System.out::println)} explicitly, or configure JUL to bind
     * {@code io.vidocq.chappe.access} to a {@code ConsoleHandler} on {@link System#out}.
     * <ul>
     *   <li>The path is the one the client asked for, the prefix of a
     *       {@linkplain Router.Builder#mount(String, Handler) mount} included.</li>
     *   <li>The client IP is read from {@code X-Forwarded-For} or {@code X-Real-IP}, but only
     *       when the direct peer is a trusted proxy: by default a loopback, private or link-local
     *       address; with {@link #accessLog(Consumer, Collection)}, only the CIDRs given there.
     *       The client is the rightmost {@code X-Forwarded-For} entry that is not a trusted proxy,
     *       since each proxy appends the address it saw and what stands to its left comes from the
     *       client. An entry that is not an IP address is never logged. A client talking to chappe
     *       directly cannot forge its IP with those headers.</li>
     *   <li>The user is read from {@code X-Forwarded-User} or {@code Gap-Auth}
     *       (oauth2-proxy), under the same trusted-proxy condition, otherwise {@code "-"}.</li>
     *   <li>The body size is the one declared by {@code Response.body().contentLength()}
     *       (may be {@code -1} for streamed/chunked bodies, indicated as {@code "-"}).</li>
     *   <li>Quotes, backslashes and every character outside printable ASCII in the logged values
     *       are escaped ({@code \"}, {@code \\}, {@code \}{@code uXXXX}), and so is the space in the
     *       unquoted address and user fields, so one request can never forge extra fields in a log
     *       line.</li>
     * </ul>
     */
    static Filter accessLog() {
        return accessLog(line -> ACCESS_LOG.log(System.Logger.Level.INFO, line));
    }

    /** Variant of {@link #accessLog()} with a custom sink. */
    static Filter accessLog(Consumer<String> sink) {
        return accessLog(sink, List.of());
    }

    /**
     * Variant of {@link #accessLog(Consumer)} with an explicit list of trusted proxies in CIDR
     * notation (e.g. {@code "10.0.0.0/8"}, {@code "192.168.1.7"}). The forwarding headers
     * {@code X-Forwarded-For}, {@code X-Real-IP}, {@code X-Forwarded-User} and {@code Gap-Auth}
     * are honored only when the direct peer matches one of these CIDRs; any other client, a
     * loopback, private or link-local one included, gets its socket address in the log, so it
     * cannot spoof its IP or user. The list replaces the loopback/private/link-local default of
     * {@link #accessLog(Consumer)}, and also tells which {@code X-Forwarded-For} entries are
     * proxies to skip when looking for the client.
     *
     * @param sink              log line sink
     * @param trustedProxyCidrs trusted proxy networks in CIDR notation; empty keeps the default
     *                          loopback/private/link-local heuristic, a non-empty list replaces it
     */
    static Filter accessLog(Consumer<String> sink, Collection<String> trustedProxyCidrs) {
        Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(trustedProxyCidrs, "trustedProxyCidrs");
        List<Cidr> cidrs = new ArrayList<>();
        for (var c : trustedProxyCidrs) {
            cidrs.add(Cidr.parse(c));
        }
        return next -> request -> {
            long startNanos = System.nanoTime();
            boolean answered = false;
            try {
                Response response = next.handle(request);
                int status = response.status().code();
                answered = true;
                long size = response.body().contentLength();
                logLine(sink, request, status, size, startNanos, cidrs);
                return response;
            } finally {
                // A failure is logged as a 500 and goes on unchanged, checked or not (CHAPPE-049).
                if (!answered) {
                    logLine(sink, request, 500, -1, startNanos, cidrs);
                }
            }
        };
    }

    private static void logLine(
            Consumer<String> sink, Request req, int status, long size, long startNanos, List<Cidr> trustedCidrs) {
        long durMs = (System.nanoTime() - startNanos) / 1_000_000L;
        String ts = ZonedDateTime.now(ZoneOffset.UTC).format(ACCESS_LOG_DATE);
        String ip = clientIp(req, trustedCidrs);
        String user = clientUser(req, trustedCidrs);
        String sizeStr = size < 0 ? "-" : Long.toString(size);
        sink.accept(logToken(ip) + " - " + logToken(user) + " [" + ts + "] \""
                + logSafe(req.method().toString()) + " " + logSafe(requestedPath(req)) + " "
                + logSafe(req.version().wireFormat()) + "\" "
                + status + " " + sizeStr + " " + durMs + "ms");
    }

    /**
     * The path the client asked for: a filter of a {@linkplain Router.Builder#mount(String, Handler) mount} is given
     * the request without the prefix of the mount (BUG-20261205-11).
     */
    private static String requestedPath(Request req) {
        Request original = req;
        while (original instanceof ForwardingRequest wrapper) {
            original = wrapper.delegate();
        }
        return original.path();
    }

    /**
     * Escapes a value written between the quotes of the request field: quotes, backslashes and every
     * char outside printable ASCII (C0 and C1 controls, line separators...).
     */
    private static String logSafe(String s) {
        return escapeForLog(s, false);
    }

    /**
     * Escapes a value written as an unquoted field (address, user): as {@link #logSafe}, and the space
     * too, so the value stays one field of the line whatever it holds.
     */
    private static String logToken(String s) {
        return escapeForLog(s, true);
    }

    private static String escapeForLog(String s, boolean escapeSpace) {
        if (s == null) return "-";
        var sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c < 0x20 || c > 0x7E || (escapeSpace && c == ' ')) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }

    /**
     * Whether {@code addr} is a trusted proxy: one of the configured CIDRs when a list is given (it replaces
     * the default), otherwise a loopback, private or link-local address.
     */
    private static boolean isTrustedProxy(InetAddress addr, List<Cidr> trustedCidrs) {
        if (!trustedCidrs.isEmpty()) {
            for (var cidr : trustedCidrs) {
                if (cidr.matches(addr)) return true;
            }
            return false;
        }
        return addr.isLoopbackAddress()
                || addr.isAnyLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isLinkLocalAddress();
    }

    /** Whether the direct peer of this request is a trusted proxy for the forwarding headers. */
    private static boolean trustsForwardingHeaders(Request req, List<Cidr> trustedCidrs) {
        var ra = req.remoteAddress();
        return ra != null && ra.getAddress() != null && isTrustedProxy(ra.getAddress(), trustedCidrs);
    }

    /**
     * The client address: from a trusted peer, the rightmost {@code X-Forwarded-For} entry that is not a trusted
     * proxy. Each proxy appends the address it saw, so the entries to the left of it are whatever the client sent.
     * The walk stops at an entry that is not an IP address, and the proxy to its right is the client; when every
     * entry is a trusted proxy, the leftmost one is. Without {@code X-Forwarded-For}, {@code X-Real-IP} when it is
     * an IP address; otherwise the socket address of the peer. Several {@code X-Forwarded-For} lines are one list
     * (RFC 9110, section 5.3): a proxy may add its own line after the client's one instead of appending to it.
     */
    private static String clientIp(Request req, List<Cidr> trustedCidrs) {
        var ra = req.remoteAddress();
        InetAddress peer = ra != null ? ra.getAddress() : null;
        if (peer == null) return "-";
        if (trustsForwardingHeaders(req, trustedCidrs)) {
            String xff = String.join(",", req.headers().all("X-Forwarded-For"));
            if (!xff.isBlank()) {
                return forwardedClient(xff, peer, trustedCidrs).getHostAddress();
            }
            InetAddress xri = ipLiteral(req.header("X-Real-IP").orElse(null));
            if (xri != null) return xri.getHostAddress();
        }
        return peer.getHostAddress();
    }

    private static InetAddress forwardedClient(String xff, InetAddress peer, List<Cidr> trustedCidrs) {
        String[] entries = xff.split(",", -1);
        InetAddress client = peer;
        for (int i = entries.length - 1; i >= 0; i--) {
            InetAddress hop = ipLiteral(entries[i]);
            if (hop == null) return client;
            client = hop;
            if (!isTrustedProxy(hop, trustedCidrs)) return hop;
        }
        return client;
    }

    /**
     * {@code s} as an IP address literal, or {@code null}: never a name lookup. An IPv6 address may be in brackets,
     * and a port after the address ({@code 1.2.3.4:5678}, {@code [2001:db8::1]:443}) is left out.
     */
    private static InetAddress ipLiteral(String s) {
        if (s == null) return null;
        String v = s.strip();
        int lastColon = v.lastIndexOf(':');
        if (v.startsWith("[")) {
            int close = v.indexOf(']');
            boolean bare = close == v.length() - 1;
            boolean withPort = close >= 0 && lastColon == close + 1 && isPort(v.substring(lastColon + 1));
            if (!bare && !withPort) return null;
            v = v.substring(1, close);
        } else if (lastColon > 0 && v.indexOf(':') == lastColon) {
            // One colon: an IPv4 address with a port. A bare IPv6 address holds several.
            if (!isPort(v.substring(lastColon + 1))) return null;
            v = v.substring(0, lastColon);
        }
        if (v.isEmpty()) return null;
        try {
            return InetAddress.ofLiteral(v);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static boolean isPort(String s) {
        if (s.isEmpty() || s.length() > 5) return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        }
        return true;
    }

    private static String clientUser(Request req, List<Cidr> trustedCidrs) {
        if (trustsForwardingHeaders(req, trustedCidrs)) {
            String u = req.header("X-Forwarded-User").orElse(null);
            if (u != null && !u.isEmpty()) return u;
            u = req.header("Gap-Auth").orElse(null);
            if (u != null && !u.isEmpty()) return u;
        }
        return "-";
    }

    /** "Compressible" heuristic based on {@code Content-Type}. */
    private static boolean isCompressible(String contentType) {
        if (contentType == null) return false;
        String ct = contentType.toLowerCase(Locale.ROOT);
        // Events are sent as they are written, uncompressed: compressed, an event would wait for the deflater's flush.
        // Before the body was compressed as it is sent, it waited for the end of the stream, which may never come
        // (BUG-20261205-16, BUG-20261210-4).
        if (ct.startsWith("text/event-stream")) return false;
        if (ct.startsWith("text/")) return true;
        if (ct.startsWith("image/svg+xml")) return true;
        // Heuristic for text-like subtypes: json, xml, javascript, wasm, manifest+json...
        return ct.startsWith("application/json")
                || ct.startsWith("application/xml")
                || ct.startsWith("application/javascript")
                || ct.startsWith("application/x-javascript")
                || ct.startsWith("application/wasm")
                || ct.startsWith("application/manifest+json")
                || ct.startsWith("application/ld+json")
                || ct.startsWith("application/xhtml+xml")
                || ct.endsWith("+json")
                || ct.endsWith("+xml");
    }

    /**
     * {@code original} with other headers and body, and the same status and trailers. The trailers are
     * still asked of {@code original}, once the body has been read, so trailers computed from the body
     * survive the filter (CHAPPE-019); rebuilding the response used to drop them.
     * <p>
     * A {@link WebSocketUpgrade} or a {@link ConnectionUpgrade} stays one, with the new headers and the same handler:
     * the transport hands the connection over only to a response of that type. Rebuilt as a plain response, it was
     * answered {@code 101} and the connection went on being read as HTTP (BUG-20261213-11). An upgrade has no body:
     * {@code body} is not used for it.
     * <p>
     * A {@link GrpcDispatch} or a {@link GrpcWebDispatch} is returned as it is, without the new headers: the transport
     * dispatches the call only to a response of that type, and the call writes its own headers. Rebuilt, the call was
     * answered an empty {@code 200} and its handler never ran (BUG-20261213-13).
     */
    private static Response withHeaders(Response original, Headers headers, Body body) {
        if (original instanceof GrpcDispatch || original instanceof GrpcWebDispatch) {
            return original;
        }
        if (original instanceof WebSocketUpgrade upgrade) {
            return new WebSocketUpgrade(upgrade.handler(), upgrade.subprotocol(), upgrade.handshakeRequest(), headers);
        }
        if (original instanceof ConnectionUpgrade upgrade) {
            return new ConnectionUpgrade(upgrade.status(), headers, upgrade.handler());
        }
        return new Response() {
            @Override
            public StatusCode status() {
                return original.status();
            }

            @Override
            public Headers headers() {
                return headers;
            }

            @Override
            public Body body() {
                return body;
            }

            @Override
            public Headers trailers() {
                return original.trailers();
            }
        };
    }
}
