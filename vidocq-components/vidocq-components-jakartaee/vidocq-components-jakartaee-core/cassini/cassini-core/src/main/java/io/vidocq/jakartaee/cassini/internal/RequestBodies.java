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
import jakarta.ws.rs.WebApplicationException;

import java.io.IOException;
import java.io.InputStream;

/**
 * Reads the body of a request whole, as the entity readers, the form parameters and the multipart readers need it,
 * bounded: a transport that does not bound the body by itself ({@link CassiniHttpExchange#boundsRequestBody()}) gets at
 * most {@value #DEFAULT_MAX_ENTITY_SIZE} bytes read, which the system property {@value #MAX_ENTITY_SIZE} changes; one
 * more is a {@code 413}, before the body is kept, and a {@code Content-Length} over the bound is refused before
 * anything is read. The JDK and servlet transports handed the raw stream over, and Cassini read it with no bound: one
 * request of a few gigabytes exhausted the heap (vidocq-security-scans#131, scan finding {@code 20261203-F7}). Chappe
 * refuses a body over its own {@code maxRequestSize}, 10 MiB by default, first.
 */
final class RequestBodies {

    /** The system property that bounds the request body, in bytes. */
    static final String MAX_ENTITY_SIZE = "io.vidocq.cassini.maxEntitySize";
    /** Default of {@link #MAX_ENTITY_SIZE}: 10 MiB, Chappe's {@code maxRequestSize}. */
    static final long DEFAULT_MAX_ENTITY_SIZE = 10L * 1024 * 1024;
    /** The largest array a JVM gives. */
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 16;
    /** RFC 9110 §15.5.14 Content Too Large. */
    private static final int CONTENT_TOO_LARGE = 413;

    private RequestBodies() {
    }

    /**
     * The whole body, read with a buffer of its {@code Content-Length} when the transport knows it: {@code readAllBytes}
     * asks for 16 KB chunks and allocates them, for bodies of a few dozen bytes. A transport that announces a length
     * shorter than what it delivers (a chunked body behind a stale header) still hands over everything up to the bound.
     *
     * @throws WebApplicationException {@code 413} past the bound
     */
    static byte[] readWhole(CassiniHttpExchange request) throws IOException {
        InputStream body = request.requestBody();
        if (body == null) return new byte[0];
        long bound = request.boundsRequestBody() ? MAX_ARRAY : maxEntitySize();
        int limit = (int) Math.min(bound, MAX_ARRAY);
        long length = request.contentLength();
        if (length > limit) throw tooLarge(bound);
        byte[] sized = length > 0 ? body.readNBytes((int) length) : new byte[0];
        int more = body.read();
        if (more < 0) return sized;
        if (sized.length >= limit) throw tooLarge(bound);
        // At most one byte past the bound, so that a larger body is told apart without being kept.
        byte[] rest = body.readNBytes(limit - sized.length);
        if (sized.length + 1 + rest.length > limit) throw tooLarge(bound);
        byte[] all = java.util.Arrays.copyOf(sized, sized.length + 1 + rest.length);
        all[sized.length] = (byte) more;
        System.arraycopy(rest, 0, all, sized.length + 1, rest.length);
        return all;
    }

    /** The bound of {@link #MAX_ENTITY_SIZE}, read each time: a value that is no positive number is ignored. */
    static long maxEntitySize() {
        Long configured = Long.getLong(MAX_ENTITY_SIZE);
        return configured == null || configured <= 0 ? DEFAULT_MAX_ENTITY_SIZE : configured;
    }

    private static WebApplicationException tooLarge(long bound) {
        return new WebApplicationException("The request entity is larger than " + bound + " bytes (system property "
                + MAX_ENTITY_SIZE + ")", CONTENT_TOO_LARGE);
    }
}
