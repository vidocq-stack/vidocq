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
package io.vidocq.jakartaee.cassini.chappe;

import io.vidocq.transport.chappe.api.Body;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The body of a streamed response, whose {@link #release()} waits for the resource method that writes it to end.
 *
 * <p>Over HTTP/1.1 Chappe reuses its {@code Request} object for the next request of the connection as soon as the
 * release returns, and never reads the body of the answer to a {@code HEAD}, so it releases it at once: the method,
 * which runs on a thread of its own and still reads the request, would read the next one. The release closes the
 * stream first, so that the method's next write fails, then waits for the method up to {@code boundMillis}. Past the
 * bound it interrupts the connection's thread, which Chappe reads as a reason to close the connection instead of
 * reusing it. Over HTTP/2 each stream has a request of its own: nothing to wait for.</p>
 */
final class DispatchBoundBody implements Body {

    private static final System.Logger LOG = System.getLogger(DispatchBoundBody.class.getName());

    private final Body delegate;
    private final CompletableFuture<?> dispatchEnded;
    private final long boundMillis;
    private final AtomicBoolean released = new AtomicBoolean();

    /**
     * @param dispatchEnded completes (normally or not) once the resource method has ended; {@code null} when there is
     *                      nothing to wait for
     */
    DispatchBoundBody(Body delegate, CompletableFuture<?> dispatchEnded, long boundMillis) {
        this.delegate = delegate;
        this.dispatchEnded = dispatchEnded;
        this.boundMillis = boundMillis;
    }

    @Override public long contentLength() { return delegate.contentLength(); }

    @Override public InputStream asInputStream() { return delegate.asInputStream(); }

    @Override public Flow.Publisher<ByteBuffer> asPublisher() { return delegate.asPublisher(); }

    @Override public boolean endsTheExchange() { return delegate.endsTheExchange(); }

    @Override
    public void release() {
        delegate.release();
        if (dispatchEnded == null || !released.compareAndSet(false, true)) return;
        try {
            dispatchEnded.get(boundMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            LOG.log(System.Logger.Level.WARNING, "The resource method of a streamed response did not end within "
                    + boundMillis + " ms of the end of the response: the connection is closed instead of reused.");
            Thread.currentThread().interrupt();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException _) {
            // the dispatch failed: it has ended all the same
        }
    }
}
