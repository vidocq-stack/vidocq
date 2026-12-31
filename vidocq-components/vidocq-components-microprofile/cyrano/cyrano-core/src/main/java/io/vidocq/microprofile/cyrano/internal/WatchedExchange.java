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
package io.vidocq.microprofile.cyrano.internal;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An exchange bounded by the read timeout of its client: the longest silence of the server, first before the headers
 * of the response, then between two pieces of its body. A body that keeps coming may last longer.
 *
 * <p>Not {@link HttpRequest#timeout()}: it ends with the headers up to JDK 25, so that a body that stalls is waited for
 * without end, and covers the whole body from JDK 26 on, which ends a steady download.</p>
 *
 * @param <T> the type of the body
 */
final class WatchedExchange<T> {

    /** The time and the alarms of the JVM; a test stands in its own. */
    interface Timer {

        /** As {@link System#nanoTime()}. */
        long nanoTime();

        /** Runs {@code task} after the delay, unless the returned future is cancelled before. */
        Future<Void> schedule(Runnable task, long delayNanos);
    }

    static final Timer JVM_TIMER = new JvmTimer();

    private static final class JvmTimer implements Timer {

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        /** On a thread of its own: the JVM fires every alarm from one, and the callbacks of the caller follow. */
        @Override
        // The returned future is the alarm, which its cancellation stops; the one that follows it only runs the task.
        @SuppressWarnings("FutureReturnValueIgnored")
        public Future<Void> schedule(Runnable task, long delayNanos) {
            var alarm = new CompletableFuture<Void>();
            alarm.completeOnTimeout(null, delayNanos, TimeUnit.NANOSECONDS)
                    .thenRunAsync(task, Thread::startVirtualThread);
            return alarm;
        }
    }

    private final Duration readTimeout;
    private final Timer timer;
    private final CompletableFuture<HttpResponse<T>> response = new CompletableFuture<>();
    private final CompletableFuture<HttpResponse<T>> exchange;
    private volatile long lastSignOfLife;
    private final AtomicReference<Future<Void>> alarm = new AtomicReference<>();

    // What follows the exchange hands its result, and its failure, to the response.
    @SuppressWarnings("FutureReturnValueIgnored")
    WatchedExchange(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> body,
                    Duration readTimeout, Timer timer) {
        this.readTimeout = readTimeout;
        this.timer = timer;
        this.lastSignOfLife = timer.nanoTime();
        this.exchange = client.sendAsync(request, headers -> {
            lastSignOfLife = timer.nanoTime();
            return new WatchedBody(body.apply(headers));
        });
        setAlarm(readTimeout.toNanos());
        exchange.whenComplete((answer, failure) -> {
            if (failure == null) {
                response.complete(answer);
            } else {
                response.completeExceptionally(failure);
            }
            alarm.get().cancel(false);
        });
    }

    /** The response, or the failure of the exchange: an {@link HttpTimeoutException} for a server that fell silent. */
    CompletableFuture<HttpResponse<T>> response() {
        return response;
    }

    /** Waits for the response; an interruption cancels the exchange. */
    HttpResponse<T> await() throws IOException, InterruptedException {
        try {
            return response.get();
        } catch (InterruptedException interrupted) {
            exchange.cancel(true);
            throw interrupted;
        } catch (ExecutionException failure) {
            throw failure.getCause() instanceof IOException io ? io : new IOException(failure.getCause());
        }
    }

    private void setAlarm(long delayNanos) {
        Future<Void> next = timer.schedule(this::checkSilence, delayNanos);
        alarm.set(next);
        if (response.isDone()) {
            next.cancel(false); // the exchange ended in between, and cancelled the previous one
        }
    }

    /** One alarm at a time, set again for what is left of the silence: a piece of body only writes the time down. */
    private void checkSilence() {
        long left = readTimeout.toNanos() - (timer.nanoTime() - lastSignOfLife);
        if (left > 0) {
            setAlarm(left);
        } else if (response.completeExceptionally(new HttpTimeoutException(
                "nothing received for " + readTimeout.toMillis() + " ms"))) {
            exchange.cancel(true);
        }
    }

    /** The subscriber of the body, which writes down when each piece arrives. */
    private final class WatchedBody implements BodySubscriber<T> {

        private final BodySubscriber<T> subscriber;

        WatchedBody(BodySubscriber<T> subscriber) {
            this.subscriber = subscriber;
        }

        @Override
        public CompletionStage<T> getBody() {
            return subscriber.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscriber.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> piece) {
            lastSignOfLife = timer.nanoTime();
            subscriber.onNext(piece);
        }

        @Override
        public void onError(Throwable failure) {
            subscriber.onError(failure);
        }

        @Override
        public void onComplete() {
            subscriber.onComplete();
        }
    }
}
