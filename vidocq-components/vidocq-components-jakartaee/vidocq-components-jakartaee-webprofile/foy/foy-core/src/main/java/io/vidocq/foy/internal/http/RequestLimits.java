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
package io.vidocq.foy.internal.http;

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
 */
public record RequestLimits(long maxChunkedRequestBodySize, long maxFormBodySize, int maxMultipartParts,
                            int maxMultipartPartHeaderSize, int maxParameterCount) {

    /**
     * 1,000 parameters by default: the default of Jetty's {@code maxFormKeys} and of Tomcat's
     * {@code maxParameterCount}. A 2 MiB form of short names otherwise holds hundreds of thousands of them.
     */
    public static final int DEFAULT_MAX_PARAMETER_COUNT = 1000;

    /** 10 MiB (chappe's Content-Length default), 2 MiB, 50 parts, 8 KiB of headers per part, 1,000 parameters. */
    public static final RequestLimits DEFAULTS =
            new RequestLimits(10L * 1024 * 1024, 2L * 1024 * 1024, 50, 8 * 1024, DEFAULT_MAX_PARAMETER_COUNT);

    public RequestLimits {
        checkSize("maxChunkedRequestBodySize", maxChunkedRequestBodySize);
        checkSize("maxFormBodySize", maxFormBodySize);
        checkCount("maxMultipartParts", maxMultipartParts);
        if (maxMultipartPartHeaderSize < 1) {
            throw new IllegalArgumentException("maxMultipartPartHeaderSize must be at least 1: "
                    + maxMultipartPartHeaderSize);
        }
        checkCount("maxParameterCount", maxParameterCount);
    }

    /** The four limits of the first releases, with {@link #DEFAULT_MAX_PARAMETER_COUNT} parameters. */
    public RequestLimits(long maxChunkedRequestBodySize, long maxFormBodySize, int maxMultipartParts,
                         int maxMultipartPartHeaderSize) {
        this(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts, maxMultipartPartHeaderSize,
                DEFAULT_MAX_PARAMETER_COUNT);
    }

    private static void checkSize(String name, long bytes) {
        if (bytes < -1) throw new IllegalArgumentException(name + " must be -1 or a byte count: " + bytes);
    }

    private static void checkCount(String name, int count) {
        if (count != -1 && count < 1) throw new IllegalArgumentException(name + " must be -1 or at least 1: " + count);
    }

    public RequestLimits withMaxChunkedRequestBodySize(long bytes) {
        return new RequestLimits(bytes, maxFormBodySize, maxMultipartParts, maxMultipartPartHeaderSize,
                maxParameterCount);
    }

    public RequestLimits withMaxFormBodySize(long bytes) {
        return new RequestLimits(maxChunkedRequestBodySize, bytes, maxMultipartParts, maxMultipartPartHeaderSize,
                maxParameterCount);
    }

    public RequestLimits withMaxMultipartParts(int parts) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, parts, maxMultipartPartHeaderSize,
                maxParameterCount);
    }

    public RequestLimits withMaxMultipartPartHeaderSize(int bytes) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts, bytes,
                maxParameterCount);
    }

    public RequestLimits withMaxParameterCount(int parameters) {
        return new RequestLimits(maxChunkedRequestBodySize, maxFormBodySize, maxMultipartParts,
                maxMultipartPartHeaderSize, parameters);
    }
}
