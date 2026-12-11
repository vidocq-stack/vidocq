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
package io.vidocq.chappe.http;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.chappe.api.Body;
import io.vidocq.chappe.api.BuildInfo;
import io.vidocq.chappe.api.FileBody;
import io.vidocq.chappe.api.Headers;
import io.vidocq.chappe.api.HttpMethod;
import io.vidocq.chappe.api.HttpVersion;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.StatusCode;
import io.vidocq.chappe.api.internal.HeaderFields;

/**
 * Serialisation of an HTTP/1.1 {@link Response} to a channel.
 * <p>
 * Optimised to minimise allocations and syscalls:
 * <ul>
 *   <li>Headers written directly char-by-char (no intermediate byte[])</li>
 *   <li>Headers + body coalesced into a single write when possible</li>
 *   <li>Body read buffer reused (no per-response allocation)</li>
 *   <li>Content-Length written directly into the buffer (no byte[20])</li>
 * </ul>
 */
public final class HttpResponseWriter {

    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte COLON = ':';
    private static final byte SPACE = ' ';
    private static final String CONTENT_LENGTH = "Content-Length";
    private static final String TRANSFER_ENCODING = "Transfer-Encoding";
    private static final String CHUNKED = "chunked";
    private static final byte[] CONTENT_LENGTH_PREFIX = "Content-Length: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONNECTION_CLOSE = "Connection: close\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONNECTION_KEEP_ALIVE =
            "Connection: keep-alive\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TRANSFER_ENCODING_CHUNKED =
            "Transfer-Encoding: chunked\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHUNK_TERMINATOR = "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LAST_CHUNK = "0\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DATE_PREFIX = "Date: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONTENT_TYPE_TEXT =
            "Content-Type: text/plain; charset=utf-8\r\n".getBytes(StandardCharsets.US_ASCII);
    // The Server header names the product alone by default, so that a public server does not tell which
    // version to aim at, and adds the version and build only when the server exposes its build info
    // (ServerConfig.exposeBuildInfo).
    private static final byte[] SERVER_DISCREET_LINE = "Server: Chappe\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SERVER_BUILD_LINE =
            ("Server: " + BuildInfo.serverHeader() + "\r\n").getBytes(StandardCharsets.US_ASCII);
    // X-Chappe-Build, written only with the build: the Server value under a non-standard name that reverse
    // proxies (NPM/openresty) usually do not rewrite, to identify the binary behind a proxy that sets its
    // own Server header.
    private static final byte[] X_CHAPPE_BUILD_LINE =
            ("X-Chappe-Build: " + BuildInfo.serverHeader() + "\r\n").getBytes(StandardCharsets.US_ASCII);

    private static final DateTimeFormatter IMF_FIXDATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);

    // Date header cache (1 second) — array published atomically via volatile reference,
    // never mutated after assignment: thread-safe immutable-object pattern.
    private static volatile long lastDateSecond;
    private static volatile byte[] cachedDateValue;

    // Pre-encoded status lines
    private static final byte[] STATUS_200 = statusLine(200, "OK");
    private static final byte[] STATUS_201 = statusLine(201, "Created");
    private static final byte[] STATUS_204 = statusLine(204, "No Content");
    private static final byte[] STATUS_301 = statusLine(301, "Moved Permanently");
    private static final byte[] STATUS_302 = statusLine(302, "Found");
    private static final byte[] STATUS_304 = statusLine(304, "Not Modified");
    private static final byte[] STATUS_400 = statusLine(400, "Bad Request");
    private static final byte[] STATUS_401 = statusLine(401, "Unauthorized");
    private static final byte[] STATUS_403 = statusLine(403, "Forbidden");
    private static final byte[] STATUS_404 = statusLine(404, "Not Found");
    private static final byte[] STATUS_405 = statusLine(405, "Method Not Allowed");
    private static final byte[] STATUS_500 = statusLine(500, "Internal Server Error");
    private static final byte[] STATUS_502 = statusLine(502, "Bad Gateway");
    private static final byte[] STATUS_503 = statusLine(503, "Service Unavailable");

    // Largest count of one transferTo of a file body. On a blocking socket sendfile returns once it sent all of it,
    // and writeTimeout bounds the call as a whole: the cap keeps that bound about how long the socket refuses
    // bytes, not how long a large file takes to reach a slow client. The server runs its connections on virtual
    // threads, where sendfile never blocks; on a platform thread, a client too slow to take this much within
    // writeTimeout is cut.
    private static final long MAX_TRANSFER = 256L * 1024;

    // Reused buffer for body reads (avoids new byte[8192] per response)
    private final byte[] bodyChunk = new byte[8192];

    // Buffer for putAsciiLong (avoids new byte[20] per Content-Length)
    private final byte[] digitsBuf = new byte[20];

    // The identity of this writer's responses: the Server line, the X-Chappe-Build line or null, and the
    // pre-encoded head of the fast path that holds them.
    private final byte[] serverLine;
    private final byte[] buildLine;
    private final byte[] fast200Prefix;

    // Bound for a single blocking channel.write() call within the current
    // write()/writeError() invocation — set at entry, read by flush(). This
    // writer is owned by exactly one HttpConnection and used single-threaded,
    // one request at a time, so a plain instance field (not a per-call
    // parameter threaded through every private helper) is safe.
    private Duration writeTimeout = Duration.ZERO;

    // The connection's watchdog, which bounds each channel.write() without a thread per write; null
    // for a writer used outside a connection, whose writes are bounded by BoundedWrites.
    private ConnectionWatchdog watchdog;

    // Whether a flush happened since the status line of the current write() was started: an
    // invalid header found after that can no longer be answered with a 500 (CHAPPE-008).
    private boolean headFlushed;

    // Fast path: pre-encoded headers for 200 OK keep-alive (without Date, without body), without the build
    // or with it
    private static final byte[] FAST_200_KA_PREFIX_DISCREET = """
            HTTP/1.1 200 OK\r
            Connection: keep-alive\r
            Content-Type: text/plain; charset=utf-8\r
            Server: Chappe\r
            """.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FAST_200_KA_PREFIX_BUILD = ("HTTP/1.1 200 OK\r\n"
                    + "Connection: keep-alive\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Server: " + BuildInfo.serverHeader() + "\r\n"
                    + "X-Chappe-Build: " + BuildInfo.serverHeader() + "\r\n")
            .getBytes(StandardCharsets.US_ASCII);

    /** A writer whose responses name Chappe without its version. */
    public HttpResponseWriter() {
        this(false);
    }

    /**
     * A writer whose responses name Chappe, with its version and build in {@code Server} and in
     * {@code X-Chappe-Build} when {@code exposeBuildInfo} is {@code true} ({@code ServerConfig.exposeBuildInfo}).
     */
    public HttpResponseWriter(boolean exposeBuildInfo) {
        this.serverLine = exposeBuildInfo ? SERVER_BUILD_LINE : SERVER_DISCREET_LINE;
        this.buildLine = exposeBuildInfo ? X_CHAPPE_BUILD_LINE : null;
        this.fast200Prefix = exposeBuildInfo ? FAST_200_KA_PREFIX_BUILD : FAST_200_KA_PREFIX_DISCREET;
    }

    /** Bounds the writes of this writer by the connection's watchdog, instead of a thread per write. */
    void boundWritesBy(ConnectionWatchdog watchdog) {
        this.watchdog = watchdog;
    }

    /** Writes {@code response} to a request of HTTP/1.1. */
    public void write(
            Response response,
            ByteBuffer buffer,
            WritableByteChannel channel,
            boolean keepAlive,
            HttpMethod method,
            Duration writeTimeout)
            throws IOException {
        write(response, buffer, channel, keepAlive, method, HttpVersion.HTTP_1_1, writeTimeout);
    }

    /** Writes {@code response} to a request of {@code method} and {@code version}. */
    public void write(
            Response response,
            ByteBuffer buffer,
            WritableByteChannel channel,
            boolean keepAlive,
            HttpMethod method,
            HttpVersion version,
            Duration writeTimeout)
            throws IOException {
        this.writeTimeout = writeTimeout;
        buffer.clear();

        int statusCode = response.status().code();
        boolean suppressBody = suppressesBody(method, statusCode);

        // ═══ FAST PATH: 200 OK, keep-alive, known body, text/plain Content-Type ═══
        // The pre-encoded prefix includes Content-Type: text/plain; charset=utf-8 — enable it
        // only if the response has exactly that header (typical Response.ok(String) case).
        // Rejecting headerCount==0 avoids lying to clients with a fake Content-Type.
        Body body = response.body();
        long contentLength = body.contentLength();
        if (statusCode == 200
                && keepAlive
                && !suppressBody
                && contentLength >= 0
                && contentLength <= 8192
                && response.headers().size() == 1
                && "text/plain; charset=utf-8".equals(response.headers().firstOrNull("Content-Type"))) {
            writeFastPath(body, contentLength, buffer, channel);
            return;
        }

        // Status line. Each field is read once, checked, then written from that same read: a
        // custom Response or Headers cannot hand back other text after the check (CHAPPE-008).
        StatusCode status = response.status();
        int code = status.code();
        String reason = status.reason();
        checkStatusLine(code, reason);
        Headers headers = response.headers();
        Framing framing = Framing.of(headers, contentLength, code, method, keepAlive, version == HttpVersion.HTTP_1_0);
        headFlushed = false;
        putStatusLine(code, reason, buffer, channel);

        putHeaders(headers, framing, buffer, channel);
        putFraming(contentLength, framing.chunked(), framing.ownLength(), buffer, channel);

        // Connection header
        putBytes(keepAlive ? CONNECTION_KEEP_ALIVE : CONNECTION_CLOSE, buffer, channel);

        // End of headers
        putBytes(CRLF, buffer, channel);

        // *** NO intermediate flush here — coalesce headers + body ***

        // Body
        if (!suppressBody) {
            if (framing.chunked()) {
                writeBodyChunked(response, body, buffer, channel);
            } else if (framing.appChunked()) {
                writeAppChunked(body, !framing.dropTransferEncoding(), buffer, channel);
            } else {
                writeBody(body, framing.bodyLimit(), buffer, channel);
            }
        }

        // Single final flush (headers + body in one write if everything fits in the buffer)
        if (buffer.position() > 0) {
            flush(buffer, channel);
        }
    }

    /**
     * How the body of a response goes out, decided before a byte of it is written.
     *
     * @param chunked               Chappe chunks a body of unknown length on a kept-alive connection
     * @param appChunked            the body is one the application chunked itself, decoded (BUG-20261211-56)
     * @param ownLength             Chappe writes the {@code Content-Length} of a body of known length
     * @param dropContentLength     the application's {@code Content-Length} is not written
     * @param dropTransferEncoding  the application's {@code Transfer-Encoding} is not written: the request is of
     *                              HTTP/1.0 (BUG-20261211-57)
     * @param bodyLimit             the bytes of the body that go out, exactly, or {@code -1} for every byte it holds:
     *                              its known length (BUG-20261211-63), or the {@code Content-Length} of the application
     *                              next to a body of unknown length sent raw (BUG-20261211-62)
     */
    private record Framing(
            boolean chunked,
            boolean appChunked,
            boolean ownLength,
            boolean dropContentLength,
            boolean dropTransferEncoding,
            long bodyLimit) {

        /**
         * The framing of a response with {@code headers}, a body of {@code contentLength}, {@code code}, to a request
         * of {@code method}, on a connection kept alive or not, of HTTP/1.0 or not.
         *
         * @throws InvalidResponseHeadException for a transfer coding other than {@code chunked} to an HTTP/1.0 request:
         *     it can neither be named to such a client (RFC 9112 §6.1) nor undone (BUG-20261211-57)
         */
        static Framing of(
                Headers headers, long contentLength, int code, HttpMethod method, boolean keepAlive, boolean http10) {
            boolean suppressBody = suppressesBody(method, code);
            boolean appTransferEncoding = headers.contains(TRANSFER_ENCODING);
            if (http10 && appTransferEncoding && !suppressBody && !List.of(CHUNKED).equals(transferCodings(headers))) {
                throw new InvalidResponseHeadException(
                        "A transfer coding other than chunked cannot be sent to an HTTP/1.0 request");
            }
            boolean chunked = contentLength < 0 && !suppressBody && keepAlive && !appTransferEncoding;
            // A body the application chunked itself is decoded, then framed again or, to an HTTP/1.0 request, sent as
            // it decodes: written as given, the bytes after its last chunk reached a client that pipelined a request
            // as the response to it (BUG-20261211-56), and an HTTP/1.0 client read the chunk framing as the body
            // (BUG-20261211-57).
            boolean appChunked = appTransferEncoding && !suppressBody && lastCodingIsChunked(headers);
            // A Content-Length of the application that is not the length of the body sent is replaced by it: sent as
            // it was, it left bytes of the body on a kept-alive connection, or kept the client waiting
            // (BUG-20261211-19). A 204 never has one, and a 304 only the application's, the length of the
            // representation a 200 would send (RFC 9110 §8.6): the length of their empty body, 0, was written
            // (BUG-20261211-54). Nor a HEAD answered with an empty body: 0 is not the length of the body a GET would
            // get, which Chappe cannot know.
            boolean noContent = code == 204;
            boolean lengthUnknown = noContent || code == 304 || (method == HttpMethod.HEAD && contentLength == 0);
            boolean ownLength = contentLength >= 0
                    && !appTransferEncoding
                    && !lengthUnknown
                    && (!headers.contains(CONTENT_LENGTH) || (!suppressBody && !declares(headers, contentLength)));
            // A body of unknown length sent raw, on a connection that ends after it, under a Content-Length of the
            // application: that length bounds it, and one that names no length is dropped. Sent as they were, a body
            // longer than its header left bytes a client that pipelined a request read as its response
            // (BUG-20261211-62).
            boolean rawUnderAppLength = contentLength < 0
                    && !suppressBody
                    && !chunked
                    && !appTransferEncoding
                    && headers.contains(CONTENT_LENGTH);
            long declared = rawUnderAppLength ? declaredLength(headers) : -1;
            long bodyLimit = contentLength >= 0 ? contentLength : declared;
            // Never both framings (RFC 9112 §6.2): a Transfer-Encoding drops the Content-Length the application set
            // (BUG-20261210-143).
            boolean dropContentLength = chunked
                    || appTransferEncoding
                    || ownLength
                    || noContent
                    || (rawUnderAppLength && declared < 0);
            return new Framing(chunked, appChunked, ownLength, dropContentLength, http10, bodyLimit);
        }

        /** Whether the application's field {@code name} is left out of the head. */
        boolean drops(String name) {
            return (dropContentLength && name.equalsIgnoreCase(CONTENT_LENGTH))
                    || (dropTransferEncoding && name.equalsIgnoreCase(TRANSFER_ENCODING));
        }
    }

    /**
     * Writes the application's headers, but those {@code framing} drops, then {@code Date}, {@code Server} and {@code
     * X-Chappe-Build} unless the application set them.
     */
    private void putHeaders(Headers headers, Framing framing, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        // Headers — direct write without allocating byte[]
        for (var entry : headers) {
            String name = entry.name();
            String value = entry.value();
            if (!HeaderFields.isValid(name, value)) {
                refuseHeader(name);
            }
            if (framing.drops(name)) continue;
            putAsciiString(name, buffer, channel);
            putByte(COLON, buffer, channel);
            putByte(SPACE, buffer, channel);
            putAsciiString(value, buffer, channel);
            putBytes(CRLF, buffer, channel);
        }

        // Date header
        if (!headers.contains("Date")) {
            putBytes(DATE_PREFIX, buffer, channel);
            putBytes(getDateValue(), buffer, channel);
            putBytes(CRLF, buffer, channel);
        }

        // Server header — unless the app set its own identity
        if (!headers.contains("Server")) {
            putBytes(serverLine, buffer, channel);
        }
        // X-Chappe-Build, when the build is exposed: non-standard header that survives behind reverse
        // proxies that rewrite the Server header (NPM, openresty, oauth2-proxy).
        if (buildLine != null && !headers.contains("X-Chappe-Build")) {
            putBytes(buildLine, buffer, channel);
        }
    }

    /** Whether a response to {@code method} with {@code statusCode} has no body on the wire. */
    private static boolean suppressesBody(HttpMethod method, int statusCode) {
        return method == HttpMethod.HEAD || statusCode == 204 || statusCode == 304;
    }

    /**
     * Whether {@link #write} would send the body of {@code response} chunked on a kept-alive connection: a body of
     * unknown length that is sent, the application setting no {@code Transfer-Encoding}. HTTP/1.0 has no chunked
     * encoding: such a response to an HTTP/1.0 request ends its connection instead (BUG-20261210-72).
     */
    static boolean needsChunking(Response response, HttpMethod method) {
        return response.body().contentLength() < 0
                && !suppressesBody(method, response.status().code())
                && !response.headers().contains(TRANSFER_ENCODING);
    }

    /**
     * Whether a body goes out under a {@code Transfer-Encoding} of the application, which ends its connection. A last
     * coding other than {@code chunked} leaves the end of the connection as the only end of the body (RFC 9112 §6.3):
     * kept alive, the client waited for an end that never came (BUG-20261211-20). A body the application chunked
     * itself is written as it is given, its framing unchecked: one framed otherwise than it says, or by bytes a client
     * sent, would end where the client is told and leave the rest read as the next response (BUG-20261211-56).
     */
    static boolean closeDelimitsAppCoding(Response response, HttpMethod method) {
        return !suppressesBody(method, response.status().code())
                && response.headers().contains(TRANSFER_ENCODING);
    }

    /**
     * The transfer codings the application names, in order, lower-cased and without their parameters, from every
     * {@code Transfer-Encoding} line.
     */
    private static List<String> transferCodings(Headers headers) {
        var codings = new ArrayList<String>();
        for (String value : headers.all(TRANSFER_ENCODING)) {
            for (String element : value.split(",", -1)) {
                int parameters = element.indexOf(';');
                String coding = (parameters < 0 ? element : element.substring(0, parameters))
                        .strip()
                        .toLowerCase(Locale.ROOT);
                if (!coding.isEmpty()) codings.add(coding);
            }
        }
        return codings;
    }

    /** Whether the last transfer coding the application names is {@code chunked}: it framed the body itself. */
    private static boolean lastCodingIsChunked(Headers headers) {
        List<String> codings = transferCodings(headers);
        return !codings.isEmpty() && CHUNKED.equals(codings.getLast());
    }

    /** The most digits a length may have: 18 always fit a {@code long}. */
    private static final int MAX_LENGTH_DIGITS = 18;

    /**
     * The length every {@code Content-Length} of the application names, or {@code -1} when one is not a single decimal
     * number of at most {@value #MAX_LENGTH_DIGITS} digits, or two disagree.
     */
    private static long declaredLength(Headers headers) {
        long declared = -1;
        for (String value : headers.all(CONTENT_LENGTH)) {
            long length = decimal(value.strip());
            if (length < 0 || (declared >= 0 && length != declared)) return -1;
            declared = length;
        }
        return declared;
    }

    /** {@code value} as a decimal number of 1 to {@value #MAX_LENGTH_DIGITS} ASCII digits, {@code -1} otherwise. */
    private static long decimal(String value) {
        if (value.isEmpty() || value.length() > MAX_LENGTH_DIGITS) return -1;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        return Long.parseLong(value);
    }

    /** Whether every {@code Content-Length} of the application is {@code length}. */
    private static boolean declares(Headers headers, long length) {
        for (String value : headers.all(CONTENT_LENGTH)) {
            if (!Long.toString(length).equals(value.strip())) return false;
        }
        return true;
    }

    /**
     * Writes {@code Transfer-Encoding: chunked} when the body goes {@code chunked} (of unknown length, on a keep-alive
     * connection, the application setting no {@code Transfer-Encoding}), or else {@code Content-Length} for a body of
     * known length when {@code ownLength}: the application set none, or one that is not the length of the body sent,
     * and no {@code Transfer-Encoding}. Never both (RFC 9112 §6.2, BUG-20261210-143).
     */
    private void putFraming(
            long contentLength, boolean chunked, boolean ownLength, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        if (chunked) {
            putBytes(TRANSFER_ENCODING_CHUNKED, buffer, channel);
        } else if (ownLength) {
            putBytes(CONTENT_LENGTH_PREFIX, buffer, channel);
            putAsciiLong(contentLength, buffer, channel);
            putBytes(CRLF, buffer, channel);
        }
    }

    /**
     * Fast path for 200 OK keep-alive with a small body and no custom headers.
     * Everything is written in a single channel.write() — 1 syscall.
     */
    private void writeFastPath(Body body, long contentLength, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        // Status + Connection
        putBytes(fast200Prefix, buffer, channel);
        // Date
        putBytes(DATE_PREFIX, buffer, channel);
        putBytes(getDateValue(), buffer, channel);
        putBytes(CRLF, buffer, channel);
        // Content-Length
        putBytes(CONTENT_LENGTH_PREFIX, buffer, channel);
        putAsciiLong(contentLength, buffer, channel);
        putBytes(CRLF, buffer, channel);
        // End of headers
        putBytes(CRLF, buffer, channel);
        // Inline body (everything fits in the 16K buffer)
        if (contentLength > 0) {
            try (InputStream in = body.asInputStream()) {
                copyBody(body, in, contentLength, buffer, channel);
            }
        }
        // Single flush
        flush(buffer, channel);
    }

    public void writeError(
            StatusCode status, String message, ByteBuffer buffer, WritableByteChannel channel, Duration writeTimeout)
            throws IOException {
        this.writeTimeout = writeTimeout;
        buffer.clear();
        putStatusLine(status, buffer, channel);

        byte[] bodyBytes = message.getBytes(StandardCharsets.UTF_8);
        putBytes(CONTENT_TYPE_TEXT, buffer, channel);
        putBytes(serverLine, buffer, channel);
        if (buildLine != null) {
            putBytes(buildLine, buffer, channel);
        }
        putBytes(CONTENT_LENGTH_PREFIX, buffer, channel);
        putAsciiLong(bodyBytes.length, buffer, channel);
        putBytes(CRLF, buffer, channel);
        putBytes(CONNECTION_CLOSE, buffer, channel);
        putBytes(CRLF, buffer, channel);
        putBytes(bodyBytes, buffer, channel);

        flush(buffer, channel);
    }

    /**
     * Writes the head of a connection-upgrade response — status line, the given headers, the
     * blank line — and flushes it. No {@code Date}, {@code Server}, {@code Connection} or
     * framing header is added. A header whose name is not a token or whose value is not a valid
     * field value is skipped, as for trailers ({@code ConnectionUpgrade} already rejects them).
     */
    public void writeUpgradeHead(
            StatusCode status, Headers headers, ByteBuffer buffer, WritableByteChannel channel, Duration writeTimeout)
            throws IOException {
        this.writeTimeout = writeTimeout;
        buffer.clear();
        putStatusLine(status, buffer, channel);
        for (var entry : headers) {
            if (!HeaderFields.isValid(entry.name(), entry.value())) {
                continue;
            }
            putAsciiString(entry.name(), buffer, channel);
            putByte(COLON, buffer, channel);
            putByte(SPACE, buffer, channel);
            putAsciiString(entry.value(), buffer, channel);
            putBytes(CRLF, buffer, channel);
        }
        putBytes(CRLF, buffer, channel);
        flush(buffer, channel);
    }

    // --- Status line ---

    private void putStatusLine(StatusCode status, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        putStatusLine(status.code(), status.reason(), buffer, channel);
    }

    private void putStatusLine(int code, String reason, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        byte[] preEncoded = preEncodedStatusLine(code);
        if (preEncoded != null) {
            putBytes(preEncoded, buffer, channel);
        } else {
            putAsciiString("HTTP/1.1 ", buffer, channel);
            putAsciiLong(code, buffer, channel);
            putByte(SPACE, buffer, channel);
            putAsciiString(reason, buffer, channel);
            putBytes(CRLF, buffer, channel);
        }
    }

    /** The pre-encoded status line of a common status code, or {@code null}. */
    private static byte[] preEncodedStatusLine(int code) {
        return switch (code) {
            case 200 -> STATUS_200;
            case 201 -> STATUS_201;
            case 204 -> STATUS_204;
            case 301 -> STATUS_301;
            case 302 -> STATUS_302;
            case 304 -> STATUS_304;
            case 400 -> STATUS_400;
            case 401 -> STATUS_401;
            case 403 -> STATUS_403;
            case 404 -> STATUS_404;
            case 405 -> STATUS_405;
            case 500 -> STATUS_500;
            case 502 -> STATUS_502;
            case 503 -> STATUS_503;
            default -> null;
        };
    }

    /**
     * Refuses a custom status line that cannot be written as is (CHAPPE-008): a code outside
     * {@code 100-999}, or a reason phrase holding CR, LF, NUL, another control or a char above
     * {@code U+00FF}. Called before anything is buffered, so the connection can still answer 500.
     */
    private static void checkStatusLine(int code, String reason) {
        if (preEncodedStatusLine(code) == null && (code < 100 || code > 999 || !HeaderFields.isFieldValue(reason))) {
            throw new InvalidResponseHeadException("Invalid status line for status " + code);
        }
    }

    /**
     * A header that cannot be written as is (CHAPPE-008): a name that is not an RFC 9110 token, or
     * a value holding CR, LF, NUL, another control or a char above {@code U+00FF}. The builder
     * already refuses such fields; this catches a response built without it. Nothing of the
     * invalid field is written. While no byte of the head has left the buffer, it throws an
     * {@link InvalidResponseHeadException} and the connection answers 500 instead; once part of a
     * very large head was flushed, it throws an {@link IOException} and the connection is dropped.
     * The message names the field and never echoes its value.
     */
    private void refuseHeader(String name) throws IOException {
        String message = HeaderFields.isToken(name)
                ? "Invalid value for response header " + name
                : "Invalid response header name: " + HeaderFields.printable(name);
        if (!headFlushed) {
            throw new InvalidResponseHeadException(message);
        }
        throw new IOException(message + " (head partly sent)");
    }

    // --- Body writers ---

    private void writeBodyChunked(Response response, Body body, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        if (body.contentLength() != 0) {
            try (InputStream in = body.asInputStream()) {
                int read;
                while ((read = in.read(bodyChunk)) != -1) {
                    putAsciiHex(read, buffer, channel);
                    putBytes(CRLF, buffer, channel);
                    putBytes(bodyChunk, 0, read, buffer, channel);
                    putBytes(CRLF, buffer, channel);
                    // Flush after each chunk so SSE events arrive without delay
                    flush(buffer, channel);
                }
            }
        }
        // Response.trailers() is queried only now, once the body is fully consumed.
        writeLastChunk(response.trailers(), buffer, channel);
    }

    /**
     * Writes a body the application chunked itself (its last transfer coding is {@code chunked}), decoded as a request
     * body is, strictly (RFC 9112 §7.1), then framed again by Chappe, each decoded read a chunk, followed by the
     * trailers the application wrote. What follows the application's last chunk is never read nor sent; a framing
     * that breaks fails the write with an {@link IOException} before a byte past the last whole piece decoded, and the
     * connection ends without a last chunk, which the client reads as a body cut short (BUG-20261211-56). Chunk
     * extensions are dropped, which RFC 9112 §7.1.1 lets an intermediary do. Unless {@code frameAgain}, for an
     * HTTP/1.0 request, the decoded bytes are sent as they are, delimited by the end of the connection, the trailers
     * dropped (BUG-20261211-57).
     */
    private void writeAppChunked(Body body, boolean frameAgain, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        var trailers = new AtomicReference<>(Headers.empty());
        try (InputStream in = body.asInputStream()) {
            var decoded = new ChunkedInputStream(
                    ByteBuffer.allocate(bodyChunk.length).flip(),
                    Channels.newChannel(in),
                    trailers::set,
                    Long.MAX_VALUE);
            int read;
            while ((read = decoded.read(bodyChunk)) != -1) {
                // A chunk of no byte would be the last one.
                if (read > 0) putDecoded(read, frameAgain, buffer, channel);
            }
        }
        if (frameAgain) writeLastChunk(trailers.get(), buffer, channel);
    }

    /** Writes and flushes {@code read} bytes of {@link #bodyChunk}, as a chunk when {@code frameAgain}. */
    private void putDecoded(int read, boolean frameAgain, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        if (frameAgain) {
            putAsciiHex(read, buffer, channel);
            putBytes(CRLF, buffer, channel);
        }
        putBytes(bodyChunk, 0, read, buffer, channel);
        if (frameAgain) putBytes(CRLF, buffer, channel);
        flush(buffer, channel);
    }

    /**
     * Writes the last chunk and the trailer section (RFC 9112 §7.1.2):
     * {@code 0\r\n}, one {@code name: value\r\n} line per trailer value, then
     * the final {@code \r\n}.
     * <p>
     * A trailer is skipped unless its name is a non-empty RFC 9110 §5.6.2
     * token and its value contains only field-vchar ({@code 0x21-0x7E}),
     * obs-text ({@code 0x80-0xFF}), SP and HTAB (RFC 9110 §5.5). Any char
     * above {@code U+00FF} is rejected too, since it cannot be written as a
     * single byte and truncating it could forge CR/LF. A trailer can therefore
     * neither inject a field nor break the framing.
     * <p>
     * Which names may appear in a trailer section (RFC 9110 §6.5.1 forbids
     * framing, routing and similar fields such as {@code Content-Length} or
     * {@code Transfer-Encoding}) is left to the caller.
     */
    private void writeLastChunk(Headers trailers, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        if (trailers.isEmpty()) {
            putBytes(CHUNK_TERMINATOR, buffer, channel);
            return;
        }
        putBytes(LAST_CHUNK, buffer, channel);
        for (var entry : trailers) {
            if (!HeaderFields.isValid(entry.name(), entry.value())) {
                continue;
            }
            putAsciiString(entry.name(), buffer, channel);
            putByte(COLON, buffer, channel);
            putByte(SPACE, buffer, channel);
            putAsciiString(entry.value(), buffer, channel);
            putBytes(CRLF, buffer, channel);
        }
        putBytes(CRLF, buffer, channel);
    }

    /**
     * Whether a known-length body may be produced live, so its reads must be
     * checked for flushing (see {@link #mayBlock(InputStream)}). In-memory
     * bodies ({@code Body.of(byte[]|String)}, or any body over a
     * {@link ByteArrayInputStream}) and file bodies never are: they keep the
     * coalesced writes without even querying the stream.
     */
    private static boolean isLiveStream(Body body, InputStream in) {
        return !(body instanceof FileBody) && !(in instanceof ByteArrayInputStream);
    }

    /**
     * Whether the next read of a live body could block. The buffered bytes
     * are then flushed, so the client receives them while the producer is
     * still running. A stream with bytes ready ({@code available() > 0}), such
     * as a classpath or jar resource, keeps filling the write buffer and is
     * written in full-buffer writes.
     */
    private static boolean mayBlock(InputStream in) throws IOException {
        return in.available() <= 0;
    }

    /**
     * Writes {@code limit} bytes of {@code body}, or every byte it holds for {@code -1}: a file body without a copy
     * when it can, any other through the write buffer.
     */
    private void writeBody(Body body, long limit, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        if (body.contentLength() == 0) return;

        // Zero-copy fast path for file bodies on raw SocketChannel
        if (body instanceof FileBody fb) {
            // Flush any buffered data first
            if (buffer.position() > 0) {
                flush(buffer, channel);
            }
            if (channel instanceof java.nio.channels.SocketChannel) {
                transferFile(fb, buffer, channel);
                return;
            }
            // For non-SocketChannel (TLS), fall through to InputStream path
        }

        // InputStream-based path. Bytes are coalesced into full write buffers,
        // except that a live stream is flushed whenever its next read could
        // block, so a partial body reaches the client while the producer is
        // still running (e.g. Servlet flushBuffer() with a declared
        // Content-Length).
        try (InputStream in = body.asInputStream()) {
            copyBody(body, in, limit, buffer, channel);
        }
    }

    /**
     * Copies {@code limit} bytes of {@code in}, the stream of {@code body}, or every byte it holds for {@code -1},
     * into full write buffers, flushing a live stream whenever its next read could block. No byte past {@code limit} is
     * read nor sent: under a {@code Content-Length}, a stream longer than its body's length sent the rest, which the
     * client of a kept-alive connection read as the next response (BUG-20261211-63).
     *
     * @throws IOException when the stream ends short of {@code limit}: the response, announced longer, is cut, and the
     *     connection ends instead of waiting for bytes that never come or leaving the client a desynchronised stream
     */
    private void copyBody(Body body, InputStream in, long limit, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        boolean flushPerRead = isLiveStream(body, in);
        long remaining = limit;
        int read;
        while (remaining != 0 && (read = in.read(bodyChunk, 0, readSize(remaining))) != -1) {
            putBytes(bodyChunk, 0, read, buffer, channel);
            if (remaining > 0) remaining -= read;
            if (flushPerRead && read > 0 && mayBlock(in)) {
                flush(buffer, channel);
            }
        }
        if (remaining > 0) {
            throw new IOException("Response body shorter than its announced length: the response is truncated");
        }
    }

    /** How much the next read of a body may take: a whole chunk, or what is left of it when that is less. */
    private int readSize(long remaining) {
        return remaining < 0 ? bodyChunk.length : (int) Math.min(bodyChunk.length, remaining);
    }

    /**
     * Sends a file body with {@code sendfile(2)}: zero copy, raw {@code SocketChannel} only, each call bounded by
     * the connection's watchdog with {@link #writeTimeout} (BUG-20261204-08).
     *
     * <p>{@code transferTo} returns 0 when the socket takes nothing right away: the JDK makes the socket of a
     * virtual thread non-blocking, so a full send buffer gives {@code EAGAIN}, not a wait. The next bytes then go
     * through the write buffer, with a write that parks until the socket takes them or the watchdog closes it at
     * {@code writeTimeout}; {@code sendfile} resumes after it. It also returns 0 past the end of a file that shrank
     * below its announced length: the read of the copy finds the end, and the response, already truncated, ends
     * the connection.
     */
    private void transferFile(FileBody fb, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        long timeoutNanos = ConnectionWatchdog.nanos(writeTimeout);
        try (var fc = FileChannel.open(fb.path(), StandardOpenOption.READ)) {
            long position = fb.offset();
            long end = position + fb.contentLength();
            while (position < end) {
                long count = Math.min(end - position, MAX_TRANSFER);
                // Without a watchdog, no sendfile: its copy below is bounded by BoundedWrites.
                long sent = watchdog != null ? watchdog.transferTo(fc, position, count, channel, timeoutNanos) : 0;
                if (sent == 0) {
                    sent = copyFileOnce(fc, position, count, buffer, channel);
                }
                position += sent;
            }
        }
    }

    /**
     * Copies the next bytes of a file body, at most a write buffer, to the channel through {@link #flush}: a
     * blocking write bounded by {@link #writeTimeout}.
     *
     * @return the number of bytes sent, at least 1
     * @throws IOException when the file ends before {@code position}: it shrank since its length was announced
     */
    private int copyFileOnce(FileChannel fc, long position, long count, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        buffer.clear();
        if (count < buffer.capacity()) {
            buffer.limit((int) count);
        }
        int read = fc.read(buffer, position);
        if (read <= 0) {
            buffer.clear();
            throw new IOException("File body shorter than its announced length: the response is truncated");
        }
        flush(buffer, channel);
        return read;
    }

    // --- Optimized write primitives ---

    /**
     * Writes a String directly into the buffer as ISO-8859-1, char by char — zero allocation.
     * Strict: a char above {@code U+00FF} has no one-byte form and is refused, never truncated
     * (its low byte could be CR or LF, CHAPPE-008). Callers validate first, so this is the last
     * line of defence.
     */
    private void putAsciiString(String s, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        for (int i = 0, len = s.length(); i < len; i++) {
            char c = s.charAt(i);
            if (c > 0xFF) {
                throw new IOException("Refusing to write a char above U+00FF in a response head");
            }
            if (!buffer.hasRemaining()) flush(buffer, channel);
            buffer.put((byte) c);
        }
    }

    /** Writes a single byte. */
    private void putByte(byte b, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        if (!buffer.hasRemaining()) flush(buffer, channel);
        buffer.put(b);
    }

    /** Writes a long as decimal ASCII directly into the buffer — zero allocation. */
    private void putAsciiLong(long value, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        if (value == 0) {
            putByte((byte) '0', buffer, channel);
            return;
        }
        int pos = digitsBuf.length;
        long v = value;
        while (v > 0) {
            digitsBuf[--pos] = (byte) ('0' + (v % 10));
            v /= 10;
        }
        putBytes(digitsBuf, pos, digitsBuf.length - pos, buffer, channel);
    }

    /** Writes an int in ASCII hex — for chunked transfer. */
    private void putAsciiHex(int value, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        if (value == 0) {
            putByte((byte) '0', buffer, channel);
            return;
        }
        int pos = digitsBuf.length;
        int v = value;
        while (v > 0) {
            int digit = v & 0xF;
            digitsBuf[--pos] = (byte) (digit < 10 ? '0' + digit : 'a' + digit - 10);
            v >>>= 4;
        }
        putBytes(digitsBuf, pos, digitsBuf.length - pos, buffer, channel);
    }

    private void putBytes(byte[] data, ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        int off = 0;
        while (off < data.length) {
            int space = buffer.remaining();
            if (space == 0) {
                flush(buffer, channel);
                space = buffer.remaining();
            }
            int toPut = Math.min(data.length - off, space);
            buffer.put(data, off, toPut);
            off += toPut;
        }
    }

    private void putBytes(byte[] data, int off, int len, ByteBuffer buffer, WritableByteChannel channel)
            throws IOException {
        int end = off + len;
        while (off < end) {
            int space = buffer.remaining();
            if (space == 0) {
                flush(buffer, channel);
                space = buffer.remaining();
            }
            int toPut = Math.min(end - off, space);
            buffer.put(data, off, toPut);
            off += toPut;
        }
    }

    /**
     * Flushes the buffer, bounding each individual {@code channel.write()}
     * call by {@link #writeTimeout} — how long the socket may refuse to
     * accept bytes we are trying to send. This bounds a single blocking
     * write, never the response as a whole: a streamed response with long
     * idle gaps between flushes (e.g. Server-Sent Events) is unaffected,
     * since {@code write} is only called — and only bounded — while there is
     * something to send.
     */
    private void flush(ByteBuffer buffer, WritableByteChannel channel) throws IOException {
        headFlushed = true;
        buffer.flip();
        if (watchdog != null) {
            long timeoutNanos = ConnectionWatchdog.nanos(writeTimeout);
            while (buffer.hasRemaining()) {
                watchdog.write(channel, buffer, timeoutNanos);
            }
        } else {
            while (buffer.hasRemaining()) {
                BoundedWrites.writeWithTimeout(channel, channel, buffer, writeTimeout);
            }
        }
        buffer.clear();
    }

    private static byte[] getDateValue() {
        long nowSecond = System.currentTimeMillis() / 1000;
        if (nowSecond != lastDateSecond || cachedDateValue == null) {
            lastDateSecond = nowSecond;
            // ZonedDateTime.format + getBytes remains the bottleneck here.
            // Cache the final value.
            cachedDateValue =
                    ZonedDateTime.now(ZoneOffset.UTC).format(IMF_FIXDATE).getBytes(StandardCharsets.US_ASCII);
        }
        return cachedDateValue;
    }

    private static byte[] statusLine(int code, String reason) {
        return ("HTTP/1.1 " + code + " " + reason + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }
}
