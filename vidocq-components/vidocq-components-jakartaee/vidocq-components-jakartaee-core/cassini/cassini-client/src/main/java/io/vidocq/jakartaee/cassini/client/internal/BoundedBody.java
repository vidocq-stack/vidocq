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
 * The body of a response, read whole as the client buffers it, with two bounds: at most {@code maxBytes} bytes, and a
 * silence of at most {@code idleNanos} between two pieces of it. Past either, the subscription is cancelled and the
 * body fails with an {@link IOException}: the call ends in a {@code ProcessingException}. The client read every body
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
    private volatile long lastPiece = System.nanoTime();

    BoundedBody(long maxBytes, long idleMillis) {
        this.maxBytes = maxBytes;
        this.idleNanos = idleMillis > 0 ? TimeUnit.MILLISECONDS.toNanos(idleMillis) : 0;
    }

    /** The handler that reads each response so. */
    static HttpResponse.BodyHandler<byte[]> handler(long maxBytes, long idleMillis) {
        return _ -> new BoundedBody(maxBytes, idleMillis);
    }

    @Override
    public CompletionStage<byte[]> getBody() {
        return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription s) {
        subscription.set(s);
        if (idleNanos > 0) watch(idleNanos);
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

    private void checkSilence() {
        if (body.isDone()) return;
        long left = idleNanos - (System.nanoTime() - lastPiece);
        if (left > 0) {
            watch(left);
        } else {
            fail(new HttpTimeoutException("Nothing of the response body received for "
                    + TimeUnit.NANOSECONDS.toMillis(idleNanos) + " ms"));
        }
    }

    private void fail(IOException failure) {
        if (body.completeExceptionally(failure)) subscription.get().cancel();
    }
}
