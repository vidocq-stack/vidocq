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

import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * What runs before chappe releases the body of a response committed over HTTP/1.x: it parks
 * chappe's connection thread until the pipeline ended, so the connection neither resets nor reads a
 * next request into the {@link Request} a servlet still reads (BUG-20261205-87). Chappe's own end of
 * the exchange comes too early otherwise: it never reads a body that the wire does not carry (HEAD,
 * 204, 304, a declared length of 0), and stops reading a live one at its end (a servlet that closed
 * it and kept running).
 *
 * <p>It returns before the pipeline ended in one case only: a live body that ended on a connection
 * chappe closes after the response ({@link #connectionReused}), for a request without a body. Its
 * client then gets the end of the connection at once, and chappe parses no next request on it: the
 * {@link Request} stays as the servlet reads it. A request with a body waits: the servlet may still
 * read it, and chappe reads it through the connection's buffer, which goes to another connection once
 * this one ended (BUG-20261205-105). A response with no body on the wire waits on such a connection
 * too: the client needs no end of connection to read it, and the servlet keeps the writes it
 * expects.</p>
 *
 * <p>While it waits, it arms chappe's disconnect probe ({@link Request#onDisconnect}): a client that
 * leaves (or that left before the head was written) closes the body, so the servlet's next write
 * fails, and the wait goes on until the pipeline ended. Only then does chappe parse the requests the
 * client pipelined before it half-closed. The probe is chappe's best effort: plaintext connections
 * without a request body only.</p>
 *
 * <p>It never waits for a thread of the application that outlives the pipeline (one
 * {@code AsyncContext.start} ran for a cycle that completed or timed out, or a thread of the
 * application's own): such a thread could hold the connection for good. It reads the copy of the
 * request the pipeline kept when it ended ({@link HttpServletRequestImpl#keepOwnCopy()}).</p>
 */
final class ExchangeHold implements Runnable {

    private final Request request;
    private final ResponsePipe pipe;
    private final boolean bodyless;
    private final CompletableFuture<Void> pipelineEnded;

    ExchangeHold(Request request, ResponsePipe pipe, boolean bodyless, CompletableFuture<Void> pipelineEnded) {
        this.request = request;
        this.pipe = pipe;
        this.bodyless = bodyless;
        this.pipelineEnded = pipelineEnded;
    }

    @Override
    public void run() {
        if (pipelineEnded.isDone()) return;
        if (!bodyless && !connectionReused(request) && request.body().contentLength() == 0) return;
        request.onDisconnect(this::failWrites);
        try {
            pipelineEnded.get();
        } catch (InterruptedException _) {
            // The server stops: the release closes the body, the servlet's next write fails, and
            // chappe closes a connection whose thread was interrupted.
            Thread.currentThread().interrupt();
        } catch (ExecutionException _) {
            // The future never completes exceptionally: nothing to wait for any more.
        }
    }

    /**
     * The client left: the servlet's next write fails, as when chappe closes the body it writes. A commit
     * that failed before its pipe existed has no write left to fail ({@code pipe} is {@code null}).
     */
    private void failWrites() {
        if (pipe == null) return;
        try {
            pipe.reader().close();
        } catch (IOException _) {
            // closing the pipe's reader throws nothing
        }
    }

    /**
     * Whether chappe serves a next request on the connection after this one: the rule of chappe's
     * {@code HttpConnection.isKeepAlive}, on the same header. {@code Connection} is a list of tokens, on one
     * line or several: HTTP/1.1 keeps the connection unless {@code close} is among them; HTTP/1.0 closes it
     * unless {@code keep-alive} is and {@code close} is not. The first line compared as a whole read
     * {@code close, TE} as a reused connection (BUG-20261209-122 in chappe).
     */
    static boolean connectionReused(Request request) {
        List<String> connection = request.headers().all("Connection");
        if (holdsToken(connection, "close")) return false;
        return request.version() == HttpVersion.HTTP_1_1 || holdsToken(connection, "keep-alive");
    }

    /** Whether an element of the comma-separated lists {@code values} is {@code token}, ignoring case and OWS. */
    private static boolean holdsToken(List<String> values, String token) {
        for (String value : values) {
            for (String element : value.split(",", -1)) {
                if (stripOws(element).equalsIgnoreCase(token)) return true;
            }
        }
        return false;
    }

    /** {@code s} without the SP and HTAB around it (OWS, RFC 9110 section 5.6.3). */
    private static String stripOws(String s) {
        int from = 0;
        int end = s.length();
        while (from < end && (s.charAt(from) == ' ' || s.charAt(from) == '\t')) from++;
        while (end > from && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) end--;
        return s.substring(from, end);
    }
}
