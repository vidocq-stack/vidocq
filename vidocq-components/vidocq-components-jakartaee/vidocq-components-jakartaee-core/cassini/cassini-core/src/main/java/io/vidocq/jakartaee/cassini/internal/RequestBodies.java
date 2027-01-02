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
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the body of a request whole, as the entity readers, the form parameters and the multipart readers need it,
 * bounded: a transport that does not bound the body by itself ({@link CassiniHttpExchange#boundsRequestBody()}) gets at
 * most {@value #DEFAULT_MAX_ENTITY_SIZE} bytes read, which the system property {@value #MAX_ENTITY_SIZE} changes; one
 * more is a {@code 413}, before the body is kept, and a {@code Content-Length} over the bound is refused before
 * anything is read. The JDK and servlet transports handed the raw stream over, and Cassini read it with no bound: one
 * request of a few gigabytes exhausted the heap. Chappe refuses a body over its own {@code maxRequestSize}, 10 MiB by
 * default, first. The bytes all the requests hold together are counted in the {@link RequestEntityBudget}.
 */
final class RequestBodies {

    /** The system property that bounds the request body, in bytes. */
    static final String MAX_ENTITY_SIZE = "io.vidocq.cassini.maxEntitySize";
    /** Default of {@link #MAX_ENTITY_SIZE}: 10 MiB, Chappe's {@code maxRequestSize}. */
    static final long DEFAULT_MAX_ENTITY_SIZE = 10L * 1024 * 1024;
    /** The largest array a JVM gives. */
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 16;
    /** The size of the chunks a body is read in, and of the largest body read with a buffer of its own size. */
    private static final int CHUNK = 64 * 1024;
    /** RFC 9110 §15.5.14 Content Too Large. */
    private static final int CONTENT_TOO_LARGE = 413;

    private RequestBodies() {
    }

    /**
     * The whole body. A body whose {@code Content-Length} is small is read with a buffer of its size:
     * {@code readAllBytes} asks for 16 KB chunks and allocates them, for bodies of a few dozen bytes. A larger one, or one
     * of unknown length, is read in chunks, each reserved in the {@link RequestEntityBudget} before it is kept: what the
     * requests of the server hold together is bounded, not only each of them. A transport that announces a length
     * shorter than what it delivers (a chunked body behind a stale header) still hands over everything up to the bound.
     *
     * @throws WebApplicationException {@code 413} past the bound or the share of the client address in the budget,
     *                                 {@code 503} when the server holds as much as it may
     */
    static byte[] readWhole(CassiniHttpExchange request) throws IOException {
        InputStream body = request.requestBody();
        if (body == null) return new byte[0];
        long bound = request.boundsRequestBody() ? MAX_ARRAY : maxEntitySize();
        int limit = (int) Math.min(bound, MAX_ARRAY);
        long length = request.contentLength();
        if (length > limit) throw tooLarge(bound);
        EntityLease lease = EntityLease.of(request);
        byte[] sized = new byte[0];
        if (length > 0 && length <= CHUNK) {
            reserve(lease, length);
            sized = body.readNBytes((int) length);
            give(lease, length - sized.length);
        }
        int more = body.read();
        if (more < 0) return sized;
        if (sized.length >= limit) throw tooLarge(bound);
        return readRest(body, sized, (byte) more, limit, bound, lease);
    }

    /**
     * The body as the transport delivers it, for an entity parameter that is the stream itself: nothing is read here,
     * nothing is copied, and nothing is counted in the {@link RequestEntityBudget}, since Cassini keeps no byte of it. A
     * transport that does not bound the body by itself gets it bounded as {@link #readWhole} bounds it: a
     * {@code Content-Length} over the bound is a {@code 413} at once, a body without one at the first byte past it.
     *
     * @throws WebApplicationException {@code 413} when the announced length is past the bound
     */
    static InputStream stream(CassiniHttpExchange request) {
        InputStream body = request.requestBody();
        if (body == null) return InputStream.nullInputStream();
        if (request.boundsRequestBody()) return body;
        long bound = maxEntitySize();
        if (request.contentLength() > bound) throw tooLarge(bound);
        return new io.vidocq.jakartaee.cassini.internal.filter.BoundedStream(body, bound);
    }

    /** The bytes after {@code sized} and {@code more}, in chunks, up to one byte past the bound. */
    private static byte[] readRest(InputStream body, byte[] sized, byte more, int limit, long bound, EntityLease lease)
            throws IOException {
        List<byte[]> parts = new ArrayList<>();
        parts.add(sized);
        reserve(lease, 1);
        parts.add(new byte[] {more});
        long total = sized.length + 1L;
        int wanted;
        byte[] chunk;
        do {
            // At most one byte past the bound, so that a larger body is told apart without being kept.
            wanted = (int) Math.min(CHUNK, limit - total + 1L);
            reserve(lease, wanted);
            chunk = body.readNBytes(wanted);
            give(lease, (long) wanted - chunk.length);
            if (chunk.length > 0) {
                parts.add(chunk);
                total += chunk.length;
                if (total > limit) throw tooLarge(bound);
            }
        } while (chunk.length == wanted); // a chunk that is short, or empty, is the end of the body
        // The chunks and the array that gathers them are held together for a moment: both are counted.
        reserve(lease, total);
        byte[] all = new byte[(int) total];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, all, at, part.length);
            at += part.length;
        }
        give(lease, total);
        return all;
    }

    private static void reserve(EntityLease lease, long bytes) {
        if (lease != null) lease.reserve(bytes);
    }

    private static void give(EntityLease lease, long bytes) {
        if (lease != null) lease.give(bytes);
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
