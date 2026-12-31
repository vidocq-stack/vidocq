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

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;

/**
 * A response whose body ends the exchange of its servlet requests once chappe released it
 * ({@link Body#release()}): after the body was written (trailers included), or the exchange failed.
 * On HTTP/1.x chappe releases the handler's response body before it drains the unread request body
 * (or closes a failed connection) and before it reads the next request of the connection into the
 * {@link io.vidocq.transport.chappe.api.Request} it recycles. So the release is where Foy's {@link ReadPump}
 * lets go of the request body ({@link HttpServletRequestImpl#handBackInput()}): the response is already
 * delivered, and chappe's drain never reads concurrently with the pump. It is also where a request that
 * kept no copy of its own starts reading as ended ({@link HttpServletRequestImpl#endExchange()}): a
 * thread of the application that outlives the request never reads the next one (BUG-20261216-03). An
 * optional hook runs before the release: the bridge waits there for the end of a committed response's
 * pipeline (BUG-20261205-87).
 *
 * <p>The response is its own body, so the hook costs one object. To chappe it is a plain
 * {@link Body}: a {@code FileBody} delegate loses chappe's sendfile path (its bytes are copied through
 * {@link Body#asInputStream()}). The bridge never wraps an upgrade response, which chappe recognises by
 * its type.</p>
 *
 * <p>Everything else (status, headers, trailers, the body's bytes and length) is the delegate's,
 * read lazily, so trailers are still evaluated after the body ({@link FoyResponse}).</p>
 */
final class InputHandBackResponse implements Response, Body {

    private static final Runnable NOTHING = () -> { /* nothing to wait for before the release */ };

    private final Response delegate;
    private final Body delegateBody;
    private final Runnable beforeRelease;
    private final List<HttpServletRequestImpl> requests;
    private final Future<?> pipelineEnded;
    private boolean released;

    /** A response handed to chappe once the pipeline of {@code requests} ended. */
    InputHandBackResponse(Response delegate, List<HttpServletRequestImpl> requests) {
        this(delegate, NOTHING, requests, null);
    }

    /**
     * Same, for a response handed to chappe while the pipeline may still run: {@code beforeRelease} runs
     * first, on chappe's thread, before the delegate's body is released. While it runs, chappe holds the
     * exchange (an HTTP/1.x connection reads no next request, the request body is not drained). The
     * requests end only when {@code pipelineEnded} is done by then: otherwise chappe closes the
     * connection, which reads no next request, and the servlet still running keeps reading its own.
     */
    InputHandBackResponse(Response delegate, Runnable beforeRelease, List<HttpServletRequestImpl> requests,
                          Future<?> pipelineEnded) {
        this.delegate = delegate;
        Body body = delegate.body();
        this.delegateBody = body == null ? Body.empty() : body;
        this.beforeRelease = beforeRelease;
        this.requests = requests;
        this.pipelineEnded = pipelineEnded;
    }

    @Override public StatusCode status() { return delegate.status(); }
    @Override public Headers headers() { return delegate.headers(); }
    @Override public Body body() { return this; }
    @Override public Headers trailers() { return delegate.trailers(); }

    @Override public long contentLength() { return delegateBody.contentLength(); }
    @Override public InputStream asInputStream() { return delegateBody.asInputStream(); }
    @Override public Flow.Publisher<ByteBuffer> asPublisher() { return delegateBody.asPublisher(); }

    @Override
    public void release() {
        if (!firstRelease()) return;
        try {
            beforeRelease.run();
        } catch (RuntimeException _) {
            // Body.release never throws; the release must happen regardless
        }
        try {
            delegateBody.release();
        } catch (RuntimeException _) {
            // Body.release never throws; the hook must run regardless
        } finally {
            endExchange();
        }
    }

    /** Whether this is the first release: chappe may release a body more than once, the hook runs once. */
    private synchronized boolean firstRelease() {
        if (released) return false;
        released = true;
        return true;
    }

    /**
     * The request bodies are handed back, and the requests end when their pipeline did: its list is
     * then complete, and read as it is; a pipeline that still runs may still add to it, so it is copied.
     */
    private void endExchange() {
        boolean ended = pipelineEnded == null || pipelineEnded.isDone();
        List<HttpServletRequestImpl> served = ended ? requests : List.copyOf(requests);
        for (int i = 0; i < served.size(); i++) served.get(i).handBackInput();
        if (!ended) return;
        for (int i = 0; i < served.size(); i++) served.get(i).endExchange();
    }
}
