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
package io.vidocq.jakartaee.foy.internal.http;

/**
 * Container ceilings on what a request may make Foy read or store, chosen by the embedder
 * ({@code FoyChappeBoot.Builder}, {@code DeployOptions}). {@code -1} lifts a size ceiling.
 *
 * @param maxChunkedRequestBodySize  bytes Foy reads from a body that declares no Content-Length
 *                                   (HTTP/1.1 chunked, HTTP/2 without content-length) before the read
 *                                   fails with {@link RequestBodyTooLargeException}; a body with a
 *                                   Content-Length is bounded by chappe ({@code ServerConfig.maxRequestSize})
 * @param maxFormBodySize            bytes of an {@code application/x-www-form-urlencoded} body parsed into
 *                                   parameters; beyond, the first {@code getParameter*} call throws
 *                                   {@link IllegalStateException} and later calls see the query-string
 *                                   parameters only
 * @param maxMultipartParts          parts in one {@code multipart/form-data} body; beyond, the parse fails
 *                                   with {@link MultipartLimitException}
 * @param maxMultipartPartHeaderSize bytes of the header section of one part (CRLFs included); beyond,
 *                                   the parse fails with {@link MultipartLimitException}
 * @param maxParameterCount          request parameters, query string, form body and multipart fields
 *                                   together (each value counts); beyond, the first {@code getParameter*}
 *                                   call throws {@link TooManyParametersException} and the parameters of
 *                                   the source that went over are dropped whole
 * @param maxActiveSessions          live HTTP sessions of the application; at the limit a new session takes
 *                                   the place of the oldest idle one that holds no login and either holds no
 *                                   attribute or was never joined by its client, else of the least recently
 *                                   used idle one that holds no login; when every session is in use or holds
 *                                   a login, the creation fails with {@code TooManySessionsException} (503
 *                                   when uncaught)
 * @param maxSessionsPerPrincipal    live sessions that hold the login of one caller; one more ends that caller's
 *                                   oldest idle login session (a session in use is spared), so that one account cannot fill {@code maxActiveSessions}
 *                                   with sessions that never make room
 * @param maxMultipartPartHeaders    header lines of one part; beyond, the parse fails with
 *                                   {@link MultipartLimitException} before the line is kept
 */
public record RequestLimits(long maxChunkedRequestBodySize, long maxFormBodySize, int maxMultipartParts,
                            int maxMultipartPartHeaderSize, int maxParameterCount, int maxActiveSessions,
                            int maxSessionsPerPrincipal, int maxMultipartPartHeaders) {

    /**
     * 1,000 parameters by default: the default of Jetty's {@code maxFormKeys} and of Tomcat's
     * {@code maxParameterCount}. A 2 MiB form of short names otherwise holds hundreds of thousands of them.
     */
    public static final int DEFAULT_MAX_PARAMETER_COUNT = 1000;

    /**
     * 10,000 live sessions by default. An empty session costs about 600 bytes and one saving a FORM target up to
     * about 4.7 KiB, so a flood of clients that never send the cookie back holds at most about 47 MiB; such
     * sessions make room for new ones, and so does any anonymous session after them: the limit refuses only when
     * every session is in use or holds a login.
     */
    public static final int DEFAULT_MAX_ACTIVE_SESSIONS = 10_000;

    /**
     * 10 logged-in sessions per caller by default: a person on a few browsers and devices stays logged in on each,
     * while one account that logs in again and again without the session cookie holds 10 sessions, not the whole
     * live session limit (BUG-20261214-16).
     */
    public static final int DEFAULT_MAX_SESSIONS_PER_PRINCIPAL = 10;

    /**
     * 16 header lines per part by default, Cassini's bound: a browser sends two (Content-Disposition, Content-Type).
     * Within the 8 KiB of a header section, 1,600 lines of 5 bytes otherwise keep a {@code Header} and a string per
     * line, and a map entry per distinct name, many times their size on the heap, for every part of the body
     * (BUG-20261219-46).
     */
    public static final int DEFAULT_MAX_MULTIPART_PART_HEADERS = 16;

    /**
     * 10 MiB (chappe's Content-Length default), 2 MiB, 50 parts, 8 KiB of headers per part, 1,000 parameters,
     * 10,000 live sessions, 10 logged-in sessions per caller, 16 header lines per part.
     */
    public static final RequestLimits DEFAULTS = new RequestLimits(10L * 1024 * 1024, 2L * 1024 * 1024, 50,
            8 * 1024, DEFAULT_MAX_PARAMETER_COUNT, DEFAULT_MAX_ACTIVE_SESSIONS, DEFAULT_MAX_SESSIONS_PER_PRINCIPAL,
            DEFAULT_MAX_MULTIPART_PART_HEADERS);

    public RequestLimits {
        checkSize("maxChunkedRequestBodySize", maxChunkedRequestBodySize);
        checkSize("maxFormBodySize", maxFormBodySize);
        checkCount("maxMultipartParts", maxMultipartParts);
        if (maxMultipartPartHeaderSize < 1) {
            throw new IllegalArgumentException("maxMultipartPartHeaderSize must be at least 1: "
                    + maxMultipartPartHeaderSize);
        }
        checkCount("maxParameterCount", maxParameterCount);
        checkCount("maxActiveSessions", maxActiveSessions);
        checkCount("maxSessionsPerPrincipal", maxSessionsPerPrincipal);
        checkCount("maxMultipartPartHeaders", maxMultipartPartHeaders);
    }

    /** The limits before the bound on the header lines of a part, with {@link #DEFAULT_MAX_MULTIPART_PART_HEADERS}. */
    public RequestLimits(long maxChunkedRequestBodySize, long maxFormBodySize, int maxMultipartParts,
                         int maxMultipartPartHeaderSize, int maxParameterCount, int maxActiveSessions,
                         int maxSessionsPerPrincipal) {
        this(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts, maxMultipartPartHeaderSize,
                maxParameterCount, maxActiveSessions, maxSessionsPerPrincipal, DEFAULT_MAX_MULTIPART_PART_HEADERS);
    }

    /** The limits before the bound per caller, with {@link #DEFAULT_MAX_SESSIONS_PER_PRINCIPAL}. */
    public RequestLimits(long maxChunkedRequestBodySize, long maxFormBodySize, int maxMultipartParts,
                         int maxMultipartPartHeaderSize, int maxParameterCount, int maxActiveSessions) {
        this(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts, maxMultipartPartHeaderSize,
                maxParameterCount, maxActiveSessions, DEFAULT_MAX_SESSIONS_PER_PRINCIPAL);
    }

    /** The four limits of the first releases, with the default parameter count and session limit. */
    public RequestLimits(long maxChunkedRequestBodySize, long maxFormBodySize, int maxMultipartParts,
                         int maxMultipartPartHeaderSize) {
        this(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts, maxMultipartPartHeaderSize,
                DEFAULT_MAX_PARAMETER_COUNT);
    }

    /** The request limits alone, with {@link #DEFAULT_MAX_ACTIVE_SESSIONS} live sessions. */
    public RequestLimits(long maxChunkedRequestBodySize, long maxFormBodySize, int maxMultipartParts,
                         int maxMultipartPartHeaderSize, int maxParameterCount) {
        this(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts, maxMultipartPartHeaderSize,
                maxParameterCount, DEFAULT_MAX_ACTIVE_SESSIONS, DEFAULT_MAX_SESSIONS_PER_PRINCIPAL);
    }

    private static void checkSize(String name, long bytes) {
        if (bytes < -1) throw new IllegalArgumentException(name + " must be -1 or a byte count: " + bytes);
    }

    private static void checkCount(String name, int count) {
        if (count != -1 && count < 1) throw new IllegalArgumentException(name + " must be -1 or at least 1: " + count);
    }

    public RequestLimits withMaxChunkedRequestBodySize(long bytes) {
        return new RequestLimits(bytes, maxFormBodySize, maxMultipartParts, maxMultipartPartHeaderSize,
                maxParameterCount, maxActiveSessions, maxSessionsPerPrincipal, maxMultipartPartHeaders);
    }

    public RequestLimits withMaxFormBodySize(long bytes) {
        return new RequestLimits(maxChunkedRequestBodySize, bytes, maxMultipartParts, maxMultipartPartHeaderSize,
                maxParameterCount, maxActiveSessions, maxSessionsPerPrincipal, maxMultipartPartHeaders);
    }

    public RequestLimits withMaxMultipartParts(int parts) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, parts, maxMultipartPartHeaderSize,
                maxParameterCount, maxActiveSessions, maxSessionsPerPrincipal, maxMultipartPartHeaders);
    }

    public RequestLimits withMaxMultipartPartHeaderSize(int bytes) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts, bytes,
                maxParameterCount, maxActiveSessions, maxSessionsPerPrincipal, maxMultipartPartHeaders);
    }

    public RequestLimits withMaxParameterCount(int parameters) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts,
                maxMultipartPartHeaderSize, parameters, maxActiveSessions, maxSessionsPerPrincipal,
                maxMultipartPartHeaders);
    }

    public RequestLimits withMaxActiveSessions(int sessions) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts,
                maxMultipartPartHeaderSize, maxParameterCount, sessions, maxSessionsPerPrincipal,
                maxMultipartPartHeaders);
    }

    public RequestLimits withMaxSessionsPerPrincipal(int sessions) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts,
                maxMultipartPartHeaderSize, maxParameterCount, maxActiveSessions, sessions, maxMultipartPartHeaders);
    }

    public RequestLimits withMaxMultipartPartHeaders(int lines) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts,
                maxMultipartPartHeaderSize, maxParameterCount, maxActiveSessions, maxSessionsPerPrincipal, lines);
    }
}
