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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;

import io.vidocq.chappe.api.HttpMethod;
import io.vidocq.chappe.api.HttpVersion;
import io.vidocq.chappe.api.ServerConfig;
import io.vidocq.chappe.api.StatusCode;
import io.vidocq.chappe.http.internal.HttpTokens;
import io.vidocq.chappe.http.internal.RequestTargets;

/**
 * Incremental HTTP/1.1 parser (RFC 9112) — state machine over a {@link ByteBuffer}.
 * <p>
 * Reads from the buffer and fills a {@link HttpRequestImpl} directly.
 * Blocks on the channel when the buffer is exhausted (virtual threads).
 */
public final class HttpRequestParser {

    private static final int CR = '\r';
    private static final int LF = '\n';
    private static final int SP = ' ';
    private static final int HTAB = '\t';
    private static final int COLON = ':';

    private static final int MAX_URI_LENGTH = 8192;
    /** Most fields of a request head, and of the trailer section of a chunked body (BUG-20261205-84). */
    static final int MAX_HEADER_COUNT = 100;

    // Common interned headers to avoid allocations
    private static final String H_HOST = "Host";
    private static final String H_CONTENT_LENGTH = "Content-Length";
    private static final String H_CONTENT_TYPE = "Content-Type";
    private static final String H_CONNECTION = "Connection";
    private static final String H_TRANSFER_ENCODING = "Transfer-Encoding";
    private static final String H_ACCEPT = "Accept";
    private static final String H_USER_AGENT = "User-Agent";

    enum State {
        REQUEST_LINE_METHOD,
        REQUEST_LINE_URI,
        REQUEST_LINE_VERSION,
        HEADER_LINE_START,
        HEADER_NAME,
        HEADER_VALUE_OWS,
        HEADER_VALUE,
        COMPLETE
    }

    private State state;
    private final StringBuilder token = new StringBuilder(256);
    private String currentHeaderName;
    private int headerBytesRead;
    /** The last byte was a CR: the next one must be the LF that ends the line (RFC 9112 §2.2). */
    private boolean crPending;

    public HttpRequestParser() {
        reset();
    }

    /** Resets the parser for the next request. */
    public void reset() {
        state = State.REQUEST_LINE_METHOD;
        token.setLength(0);
        currentHeaderName = null;
        headerBytesRead = 0;
        crPending = false;
    }

    /**
     * Parses a request from the channel into the request object.
     *
     * @param buffer  the read buffer (shared with the connection)
     * @param channel the socket channel used to read more data
     * @param target  the request object to fill
     * @param config  the server configuration (limits)
     * @return parsing result
     * @throws ParseException if the request is malformed
     * @throws IOException    if an I/O error occurs
     */
    public ParseResult parse(
            ByteBuffer buffer, ReadableByteChannel channel, HttpRequestImpl target, ServerConfig config)
            throws ParseException, IOException {

        while (true) {
            if (!buffer.hasRemaining() && ReadBuffers.compactAndRead(buffer, channel) == -1) {
                return ParseResult.CONNECTION_CLOSED;
            }

            while (buffer.hasRemaining()) {
                int b = buffer.get() & 0xFF;
                headerBytesRead++;

                if (headerBytesRead > config.maxHeaderSize()) {
                    throw new ParseException(
                            StatusCode.of(431, "Request Header Fields Too Large"),
                            "Headers exceed " + config.maxHeaderSize() + " bytes");
                }

                consume(b, target);
                if (state == State.COMPLETE) {
                    return ParseResult.COMPLETE;
                }
            }
        }
    }

    /**
     * Feeds one byte to the state machine; the request is parsed once the state is {@link State#COMPLETE}.
     * <p>
     * A CR is taken here, never by a state: it ends a line only with the LF right after it, and the state sees that
     * LF alone. A CR followed by anything else is refused (RFC 9112 §2.2): it used to be dropped where it stood, so
     * {@code Content-Length: 4<CR>2} read as 42, and a line starting with a CR as a field, where a front proxy that
     * ends a line at a CR or keeps it in the value reads another framing (BUG-20261205-104). A LF without the CR
     * before it is refused too, as RFC 9112 §2.2 allows: it used to end the line, where a front proxy that keeps it
     * in the value, or replaces it with SP, reads one field where Chappe read two (BUG-20261209-121).
     */
    private void consume(int b, HttpRequestImpl target) throws ParseException {
        if (crPending) {
            if (b != LF) {
                throw badRequest("Bare CR in request head");
            }
            crPending = false;
        } else if (b == CR) {
            crPending = true;
            return;
        } else if (b == LF) {
            throw badRequest("Bare LF in request head");
        }
        switch (state) {
            case REQUEST_LINE_METHOD -> onMethodByte(b, target);
            case REQUEST_LINE_URI -> onUriByte(b, target);
            case REQUEST_LINE_VERSION -> onVersionByte(b, target);
            case HEADER_LINE_START -> onHeaderLineStartByte(b);
            case HEADER_NAME -> onHeaderNameByte(b);
            case HEADER_VALUE_OWS -> onHeaderValueOwsByte(b, target);
            case HEADER_VALUE -> onHeaderValueByte(b, target);
            case COMPLETE -> {
                // Should not happen here: the caller returns as soon as the state is COMPLETE
            }
        }
    }

    private void onMethodByte(int b, HttpRequestImpl target) throws ParseException {
        switch (b) {
            case SP -> {
                target.method = resolveMethod(token);
                token.setLength(0);
                state = State.REQUEST_LINE_URI;
            }
            case LF -> {
                // Empty lines before request-line: ignore (RFC 9112 §2.2)
                if (!token.isEmpty()) {
                    throw badRequest("Unexpected line break in request method");
                }
                headerBytesRead = 0; // do not count empty lines
            }
            default -> token.append((char) b);
        }
    }

    private void onUriByte(int b, HttpRequestImpl target) throws ParseException {
        switch (b) {
            case SP -> {
                if (token.length() > MAX_URI_LENGTH) {
                    throw new ParseException(StatusCode.URI_TOO_LONG, "URI exceeds " + MAX_URI_LENGTH + " bytes");
                }
                target.rawUri = internUri(token);
                // One of the four forms, without a fragment (RFC 9112 §3.2): uri() is built from it, and another
                // target moved the path of uri() away from the one the router matched (BUG-20261205-86).
                if (!RequestTargets.isHttp1Target(target.rawUri, target.method)) {
                    throw badRequest("Invalid request target");
                }
                token.setLength(0);
                state = State.REQUEST_LINE_VERSION;
            }
            case LF -> throw badRequest("Unexpected line break in URI");
            default -> token.append((char) b);
        }
    }

    private void onVersionByte(int b, HttpRequestImpl target) throws ParseException {
        switch (b) {
            case LF -> {
                target.version = resolveVersion(token);
                // A method unknown is answered once the request line is known to be one: a malformed line is a 400,
                // whatever its first word (BUG-20261211-15)
                if (target.method == null) throw new ParseException(StatusCode.NOT_IMPLEMENTED, "Unknown method");
                token.setLength(0);
                state = State.HEADER_LINE_START;
            }
            default -> token.append((char) b);
        }
    }

    private void onHeaderLineStartByte(int b) throws ParseException {
        switch (b) {
            case LF -> state = State.COMPLETE; // End of headers
            case SP, HTAB -> throw badRequest("Obsolete header line folding not supported"); // RFC 9112 §5.2
            default -> {
                checkNameByte(b);
                token.setLength(0);
                token.append((char) b);
                state = State.HEADER_NAME;
            }
        }
    }

    private void onHeaderNameByte(int b) throws ParseException {
        switch (b) {
            case COLON -> {
                currentHeaderName = internHeaderName(token);
                token.setLength(0);
                state = State.HEADER_VALUE_OWS;
            }
            case SP, HTAB -> throw badRequest("Space before colon in header name");
            case LF -> throw badRequest("Unexpected line break in header name");
            default -> {
                checkNameByte(b);
                token.append((char) b);
            }
        }
    }

    /**
     * A field name is a token (RFC 9110 §5.1). Any other byte made a field that a front proxy may read under another
     * name, or drop the byte of and read as {@code Content-Length} (BUG-20261205-104).
     */
    private static void checkNameByte(int b) throws ParseException {
        if (!ChunkSizeLine.isTchar(b)) {
            throw badRequest("Invalid character in header name");
        }
    }

    /**
     * A field value holds SP, HTAB, visible characters and obs-text, no other control byte (RFC 9110 §5.5). A NUL,
     * VT, FF or DEL used to be kept, and trimmed off {@code Content-Length} and {@code Transfer-Encoding} where a
     * front proxy may not (BUG-20261205-104).
     */
    private static void checkValueByte(int b) throws ParseException {
        if (!ChunkSizeLine.isBws(b) && !ChunkSizeLine.isVisibleOrObsText(b)) {
            throw badRequest("Invalid character in header value");
        }
    }

    private void onHeaderValueOwsByte(int b, HttpRequestImpl target) throws ParseException {
        switch (b) {
            case SP, HTAB -> {
                // Skip OWS
            }
            case LF -> {
                // Header with empty value
                addHeader(target, currentHeaderName, "");
                state = State.HEADER_LINE_START;
            }
            default -> {
                checkValueByte(b);
                token.setLength(0);
                token.append((char) b);
                state = State.HEADER_VALUE;
            }
        }
    }

    private void onHeaderValueByte(int b, HttpRequestImpl target) throws ParseException {
        switch (b) {
            case LF -> {
                // Trim trailing OWS
                var value = trimTrailingOws(token);
                addHeader(target, currentHeaderName, value);
                state = State.HEADER_LINE_START;
            }
            default -> {
                checkValueByte(b);
                token.append((char) b);
            }
        }
    }

    // --- Helpers ---

    private static HttpMethod resolveMethod(StringBuilder sb) throws ParseException {
        // Fast path for common methods
        return switch (sb.length()) {
            case 3 -> {
                if (matches(sb, "GET")) yield HttpMethod.GET;
                if (matches(sb, "PUT")) yield HttpMethod.PUT;
                yield parseMethodSlow(sb);
            }
            case 4 -> {
                if (matches(sb, "POST")) yield HttpMethod.POST;
                if (matches(sb, "HEAD")) yield HttpMethod.HEAD;
                yield parseMethodSlow(sb);
            }
            case 5 -> {
                if (matches(sb, "PATCH")) yield HttpMethod.PATCH;
                if (matches(sb, "TRACE")) yield HttpMethod.TRACE;
                yield parseMethodSlow(sb);
            }
            case 6 -> {
                if (matches(sb, "DELETE")) yield HttpMethod.DELETE;
                yield parseMethodSlow(sb);
            }
            case 7 -> {
                if (matches(sb, "OPTIONS")) yield HttpMethod.OPTIONS;
                if (matches(sb, "CONNECT")) yield HttpMethod.CONNECT;
                yield parseMethodSlow(sb);
            }
            default -> parseMethodSlow(sb);
        };
    }

    /**
     * A method is a case-sensitive token (RFC 9110 §9.1): {@code head} is a method Chappe does not implement, never
     * {@code HEAD}, whose response has no body where a front proxy waits for one (BUG-20261205-104).
     * {@link HttpMethod#of(String)} ignores the case, so it is not used here.
     *
     * @return the method, {@code null} for a token that names none Chappe implements: the {@code 501} waits for the
     *     end of the request line, which may still be malformed (BUG-20261211-15)
     */
    private static HttpMethod parseMethodSlow(StringBuilder sb) throws ParseException {
        if (!HttpTokens.isToken(sb)) {
            throw badRequest("Invalid request method");
        }
        return HttpTokens.method(sb);
    }

    private static boolean matches(StringBuilder sb, String expected) {
        if (sb.length() != expected.length()) return false;
        for (int i = 0; i < expected.length(); i++) {
            if (sb.charAt(i) != expected.charAt(i)) return false;
        }
        return true;
    }

    private static HttpVersion resolveVersion(StringBuilder sb) throws ParseException {
        if (matches(sb, "HTTP/1.1")) return HttpVersion.HTTP_1_1;
        if (matches(sb, "HTTP/1.0")) return HttpVersion.HTTP_1_0;
        throw badRequest("Unsupported HTTP version"); // not echoed: bytes of the client (BUG-20261211-15)
    }

    private static String internHeaderName(StringBuilder sb) {
        // Intern common names to avoid allocations
        if (matchesIgnoreCase(sb, H_HOST)) return H_HOST;
        if (matchesIgnoreCase(sb, H_CONTENT_LENGTH)) return H_CONTENT_LENGTH;
        if (matchesIgnoreCase(sb, H_CONTENT_TYPE)) return H_CONTENT_TYPE;
        if (matchesIgnoreCase(sb, H_CONNECTION)) return H_CONNECTION;
        if (matchesIgnoreCase(sb, H_TRANSFER_ENCODING)) return H_TRANSFER_ENCODING;
        if (matchesIgnoreCase(sb, H_ACCEPT)) return H_ACCEPT;
        if (matchesIgnoreCase(sb, H_USER_AGENT)) return H_USER_AGENT;
        return sb.toString();
    }

    private static boolean matchesIgnoreCase(StringBuilder sb, String expected) {
        if (sb.length() != expected.length()) return false;
        for (int i = 0; i < expected.length(); i++) {
            if (Character.toLowerCase(sb.charAt(i)) != Character.toLowerCase(expected.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    // Common interned header values
    private static final String V_KEEP_ALIVE = "keep-alive";
    private static final String V_CLOSE = "close";
    private static final String V_CHUNKED = "chunked";
    private static final String V_GZIP = "gzip";
    private static final String V_GZIP_DEFLATE = "gzip, deflate";
    private static final String V_TEXT_HTML = "text/html";
    private static final String V_TEXT_PLAIN = "text/plain";
    private static final String V_APP_JSON = "application/json";
    private static final String V_ZERO = "0";

    private static String trimTrailingOws(StringBuilder sb) {
        int end = sb.length();
        while (end > 0 && (sb.charAt(end - 1) == ' ' || sb.charAt(end - 1) == '\t')) {
            end--;
        }
        // Fast path: no trimming needed
        if (end == sb.length()) {
            return internValue(sb);
        }
        // Slow path: creates a substring
        sb.setLength(end);
        return internValue(sb);
    }

    private static final String V_TEXT_PLAIN_UTF8 = "text/plain; charset=utf-8";
    private static final String U_ROOT = "/";

    private static String internUri(StringBuilder sb) {
        if (sb.length() == 1 && sb.charAt(0) == '/') return U_ROOT;
        return sb.toString();
    }

    /** Interns common header values to avoid allocations. */
    private static String internValue(StringBuilder sb) {
        return switch (sb.length()) {
            case 1 -> {
                if (sb.charAt(0) == '0') yield V_ZERO;
                yield sb.toString();
            }
            case 4 -> {
                if (matchesIgnoreCase(sb, V_GZIP)) yield V_GZIP;
                yield sb.toString();
            }
            case 5 -> {
                if (matchesIgnoreCase(sb, V_CLOSE)) yield V_CLOSE;
                yield sb.toString();
            }
            case 7 -> {
                if (matchesIgnoreCase(sb, V_CHUNKED)) yield V_CHUNKED;
                yield sb.toString();
            }
            case 9 -> {
                if (matchesIgnoreCase(sb, V_TEXT_HTML)) yield V_TEXT_HTML;
                yield sb.toString();
            }
            case 10 -> {
                if (matchesIgnoreCase(sb, V_KEEP_ALIVE)) yield V_KEEP_ALIVE;
                if (matchesIgnoreCase(sb, V_TEXT_PLAIN)) yield V_TEXT_PLAIN;
                yield sb.toString();
            }
            case 13 -> {
                if (matchesIgnoreCase(sb, V_GZIP_DEFLATE)) yield V_GZIP_DEFLATE;
                yield sb.toString();
            }
            case 16 -> {
                if (matchesIgnoreCase(sb, V_APP_JSON)) yield V_APP_JSON;
                yield sb.toString();
            }
            case 25 -> {
                if (matchesIgnoreCase(sb, V_TEXT_PLAIN_UTF8)) yield V_TEXT_PLAIN_UTF8;
                yield sb.toString();
            }
            default -> sb.toString();
        };
    }

    private void addHeader(HttpRequestImpl target, String name, String value) throws ParseException {
        if (target.headerCount >= MAX_HEADER_COUNT) {
            throw new ParseException(
                    StatusCode.of(431, "Request Header Fields Too Large"),
                    "Too many headers (max " + MAX_HEADER_COUNT + ")");
        }
        target.addHeader(name, value);
    }

    private static ParseException badRequest(String message) {
        return new ParseException(StatusCode.BAD_REQUEST, message);
    }
}
