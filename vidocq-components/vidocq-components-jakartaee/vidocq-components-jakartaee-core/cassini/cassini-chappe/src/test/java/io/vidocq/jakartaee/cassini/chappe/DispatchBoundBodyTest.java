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
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The body of a streamed response delegates to the body it wraps, and waits in its release for the dispatch to end. */
class DispatchBoundBodyTest {

    private static final class CountingBody implements Body {
        final AtomicInteger releases = new AtomicInteger();
        final InputStream stream = new ByteArrayInputStream(new byte[3]);

        @Override public long contentLength() { return -1; }
        @Override public InputStream asInputStream() { return stream; }
        @Override public Flow.Publisher<ByteBuffer> asPublisher() { return null; }
        @Override public boolean endsTheExchange() { return true; }
        @Override public void release() { releases.incrementAndGet(); }
    }

    @Test
    void itDelegatesWhatItDoesNotBound() {
        var inner = new CountingBody();
        var body = new DispatchBoundBody(inner, new CompletableFuture<Void>(), 10);

        assertEquals(-1, body.contentLength());
        assertEquals(inner.stream, body.asInputStream());
        assertEquals(null, body.asPublisher());
        assertTrue(body.endsTheExchange());
    }

    @Test
    void theReleaseReleasesTheBodyThenReturnsOnceTheDispatchEnded() {
        var inner = new CountingBody();
        var done = CompletableFuture.<Void>completedFuture(null);

        new DispatchBoundBody(inner, done, 5_000).release();

        assertEquals(1, inner.releases.get());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void aFailedDispatchHasEndedAsWell() {
        var failed = CompletableFuture.<Void>failedFuture(new IllegalStateException("boom"));

        new DispatchBoundBody(new CountingBody(), failed, 5_000).release();

        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void aDispatchThatHasNotEndedInTimeInterruptsTheThreadSoTheConnectionCloses() {
        try {
            new DispatchBoundBody(new CountingBody(), new CompletableFuture<Void>(), 50).release();

            assertTrue(Thread.interrupted(), "the connection's thread is interrupted, which closes the connection");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aReleaseThatIsInterruptedKeepsTheInterruptAndDoesNotWaitOnAgain() {
        var body = new DispatchBoundBody(new CountingBody(), new CompletableFuture<Void>(), 60_000);
        Thread.currentThread().interrupt();
        try {
            body.release();

            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void theWaitHappensOnceAndNothingWaitsWithoutADispatch() {
        var inner = new CountingBody();
        var body = new DispatchBoundBody(inner, new CompletableFuture<Void>(), 20);
        try {
            body.release();
            Thread.interrupted();
            body.release();

            assertFalse(Thread.currentThread().isInterrupted(), "the second release waits for nothing");
            assertEquals(2, inner.releases.get());
        } finally {
            Thread.interrupted();
        }
        new DispatchBoundBody(inner, null, 20).release();
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
