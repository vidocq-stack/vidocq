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
package io.vidocq.foy.internal.bridge;

import io.vidocq.chappe.api.HttpVersion;
import io.vidocq.chappe.api.Request;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * What runs before chappe releases the body of a response committed over HTTP/1.x: it parks
 * chappe's connection thread until the pipeline ended, so the connection reads no next request into
 * the {@link Request} a servlet still reads (BUG-20261205-87). Chappe's own end of the exchange
 * comes too early otherwise: it never reads a body that the wire does not carry (HEAD, 204, 304, a
 * declared length of 0), and stops reading a live one at its end (a servlet that closed it and kept
 * running).
 *
 * <p>It does not wait when nothing would be read after it: the pipeline already ended, the body
 * failed (the client left while it was written, or the servlet aborted it: the connection closes),
 * or a live body ended on a connection chappe closes after the response, whose client then gets the
 * end of the connection at once. A response with no body on the wire still waits on such a
 * connection: the client needs no end of connection to read it, and the servlet keeps the writes it
 * expects.</p>
 *
 * <p>While it waits, it arms chappe's disconnect probe ({@link Request#onDisconnect}): a client that
 * leaves (or that left before the head was written) ends the wait, chappe's release then closes the
 * body, and the servlet's next write fails. The probe is chappe's best effort: plaintext connections
 * without a request body only.</p>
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
        if (pipelineEnded.isDone() || pipe.failed()) return;
        if (!bodyless && !connectionReused(request)) return;
        var clientLeft = new CompletableFuture<Void>();
        request.onDisconnect(() -> clientLeft.complete(null));
        try {
            CompletableFuture.anyOf(pipelineEnded, clientLeft).get();
        } catch (InterruptedException _) {
            // The server stops: the release closes the body, and the servlet's next write fails.
            Thread.currentThread().interrupt();
        } catch (ExecutionException _) {
            // Neither future completes exceptionally: nothing to wait for any more.
        }
    }

    /**
     * Whether chappe serves a next request on the connection after this one: the rule of chappe's
     * {@code HttpConnection.isKeepAlive}, on the same header. HTTP/1.1 keeps the connection unless
     * {@code Connection: close}; HTTP/1.0 closes it unless {@code Connection: keep-alive}.
     */
    static boolean connectionReused(Request request) {
        String connection = request.headers().firstOrNull("Connection");
        if (request.version() == HttpVersion.HTTP_1_1) return !"close".equalsIgnoreCase(connection);
        return "keep-alive".equalsIgnoreCase(connection);
    }
}
