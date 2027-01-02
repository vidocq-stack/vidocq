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
package io.vidocq.jakartaee.cassini.client.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/**
 * The body of a response, read whole as the client buffers it, with three bounds: at most {@code maxBytes} bytes, a
 * silence of at most {@code idleNanos} between two pieces of it, and, when the call has a deadline, its end. Past any of
 * them, the subscription is cancelled and the body fails with an {@link IOException}: the call ends in a
 * {@code ProcessingException}. The client read every body
 * with {@code BodyHandlers.ofByteArray()}, with no bound, and its read timeout stopped once the headers arrived, so a
 * server that sent them and then fell silent held the call forever (vidocq-security-scans#136).
 */
final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {

    private final long maxBytes;
    /** 0: no bound on the silence. */
    private final long idleNanos;
    private final CompletableFuture<byte[]> body = new CompletableFuture<>();
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final java.util.concurrent.atomic.AtomicReference<Flow.Subscription> subscription =
            new java.util.concurrent.atomic.AtomicReference<>();
    /** The {@link System#nanoTime()} at which the call must be over; meaningless when {@code callMillis} is 0. */
    private final long deadline;
    /** 0: the call has no deadline. */
    private final long callMillis;
    private volatile long lastPiece = System.nanoTime();

    BoundedBody(long maxBytes, long idleMillis, long callMillis, long deadline) {
        this.maxBytes = maxBytes;
        this.idleNanos = idleMillis > 0 ? TimeUnit.MILLISECONDS.toNanos(idleMillis) : 0;
        this.callMillis = callMillis > 0 ? callMillis : 0;
        this.deadline = deadline;
    }

    /**
     * The handler that reads each response so. The silence of an event stream is not bounded: it stays silent between
     * its events.
     *
     * @param idleMillis the silence between two pieces, 0 for none
     * @param callMillis the length of the whole call, 0 for no deadline
     * @param startNanos the {@link System#nanoTime()} at which the call started
     */
    static HttpResponse.BodyHandler<byte[]> handler(long maxBytes, long idleMillis, long callMillis, long startNanos) {
        long deadline = startNanos + TimeUnit.MILLISECONDS.toNanos(Math.max(callMillis, 0));
        return info -> new BoundedBody(maxBytes, isEventStream(info) ? 0 : idleMillis, callMillis, deadline);
    }

    private static boolean isEventStream(HttpResponse.ResponseInfo info) {
        return info.headers().firstValue("Content-Type")
                .map(type -> type.strip().regionMatches(true, 0, EVENT_STREAM, 0, EVENT_STREAM.length()))
                .orElse(false);
    }

    private static final String EVENT_STREAM = "text/event-stream";

    @Override
    public CompletionStage<byte[]> getBody() {
        return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription s) {
        subscription.set(s);
        long first = nextCheck();
        if (first > 0) watch(first);
        s.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(List<ByteBuffer> pieces) {
        lastPiece = System.nanoTime();
        for (ByteBuffer piece : pieces) {
            if (bytes.size() + (long) piece.remaining() > maxBytes) {
                fail(new IOException("The response body is larger than " + maxBytes + " bytes (property "
                        + CassiniInvocationBuilder.MAX_ENTITY_SIZE + ")"));
                return;
            }
            byte[] chunk = new byte[piece.remaining()];
            piece.get(chunk);
            bytes.writeBytes(chunk);
        }
    }

    @Override
    public void onError(Throwable failure) {
        body.completeExceptionally(failure);
    }

    @Override
    public void onComplete() {
        body.complete(bytes.toByteArray());
    }

    /** Checks the silence once {@code delayNanos} passed, and again for what is left of it while pieces come. */
    private void watch(long delayNanos) {
        CompletableFuture.delayedExecutor(delayNanos, TimeUnit.NANOSECONDS, Thread::startVirtualThread)
                .execute(this::checkSilence);
    }

    /** Nanoseconds until the next thing to check, the silence or the end of the call; 0 when neither is bounded. */
    private long nextCheck() {
        long now = System.nanoTime();
        long silence = idleNanos > 0 ? Math.max(idleNanos - (now - lastPiece), 1) : 0;
        long call = callMillis > 0 ? Math.max(deadline - now, 1) : 0;
        if (silence == 0) return call;
        return call == 0 ? silence : Math.min(silence, call);
    }

    private void checkSilence() {
        if (body.isDone()) return;
        if (callMillis > 0 && System.nanoTime() - deadline >= 0) {
            fail(new HttpTimeoutException("The call did not end within " + callMillis + " ms"));
        } else if (idleNanos > 0 && System.nanoTime() - lastPiece >= idleNanos) {
            fail(new HttpTimeoutException("Nothing of the response body received for "
                    + TimeUnit.NANOSECONDS.toMillis(idleNanos) + " ms"));
        } else {
            watch(nextCheck());
        }
    }

    private void fail(IOException failure) {
        if (body.completeExceptionally(failure)) subscription.get().cancel();
    }
}
