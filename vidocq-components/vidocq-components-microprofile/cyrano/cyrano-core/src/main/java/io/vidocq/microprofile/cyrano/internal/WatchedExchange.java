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
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An exchange bounded by the waits of its client ({@link CyranoTimeouts}): the headers of the response, from the
 * sending of the request; the silence between two pieces of its body, which a response of {@code text/event-stream}
 * is not held to; and the whole call. A body that keeps coming may last longer than the first two.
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

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final String EVENT_STREAM = "text/event-stream";

    /** When a wait runs out, and what is reported then. */
    private record Due(long at, String message) {
    }

    private final CyranoTimeouts timeouts;
    private final Timer timer;
    private final CompletableFuture<HttpResponse<T>> response = new CompletableFuture<>();
    private final CompletableFuture<HttpResponse<T>> exchange;
    /** When the request was sent: the wait for the headers counts from here. */
    private final long sent;
    /** When the call began, which a redirection does not change. */
    private final long callStart;
    private volatile long lastSignOfLife;
    private volatile boolean headersReceived;
    /** False for an event stream, which stays silent between its events. */
    private volatile boolean bodyIdleApplies = true;
    private final AtomicReference<Future<Void>> alarm = new AtomicReference<>();

    // What follows the exchange hands its result, and its failure, to the response.
    @SuppressWarnings("FutureReturnValueIgnored")
    WatchedExchange(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> body,
                    CyranoTimeouts timeouts, Timer timer, long callStart) {
        this.timeouts = timeouts;
        this.timer = timer;
        this.sent = timer.nanoTime();
        this.callStart = callStart;
        this.lastSignOfLife = sent;
        this.exchange = client.sendAsync(request, headers -> {
            lastSignOfLife = timer.nanoTime();
            bodyIdleApplies = headers.headers().firstValue("Content-Type")
                    .map(type -> !type.strip().regionMatches(true, 0, EVENT_STREAM, 0, EVENT_STREAM.length()))
                    .orElse(true);
            headersReceived = true;
            // The wait that ends next is no longer the one of the headers.
            setAlarm();
            return new WatchedBody(body.apply(headers));
        });
        setAlarm();
        exchange.whenComplete((answer, failure) -> {
            if (failure == null) {
                response.complete(answer);
            } else {
                response.completeExceptionally(failure);
            }
            cancelAlarm();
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

    /** The wait that runs out first, or {@code null} when none is bounded. */
    private Due nextDue() {
        return earlier(phaseDue(), timeouts.callMs(), callStart, "The call did not end within ");
    }

    /** The wait of the phase the exchange is in: the headers, or the silence of the body; {@code null} for none. */
    private Due phaseDue() {
        Due headers = earlier(null, timeouts.headersMs(), sent, "No response headers within ");
        Due body = bodyIdleApplies
                ? earlier(null, timeouts.bodyIdleMs(), lastSignOfLife, "Nothing of the response body received for ")
                : null;
        // The flags are set by the callbacks of the exchange, on other threads: read once each, here.
        return headersReceived ? body : headers;
    }

    private static Due earlier(Due current, long ms, long from, String message) {
        if (ms <= 0) {
            return current;
        }
        long at = from + ms * NANOS_PER_MILLI;
        return current == null || at - current.at() < 0 ? new Due(at, message + ms + " ms") : current;
    }

    private void cancelAlarm() {
        Future<Void> previous = alarm.getAndSet(null);
        if (previous != null) {
            previous.cancel(false);
        }
    }

    /** One alarm at a time, for the wait that ends next. */
    private void setAlarm() {
        Due due = nextDue();
        if (due == null) {
            cancelAlarm();
            return;
        }
        Future<Void> next = timer.schedule(this::checkWaits, Math.max(0, due.at() - timer.nanoTime()));
        Future<Void> previous = alarm.getAndSet(next);
        if (previous != null) {
            previous.cancel(false);
        }
        if (response.isDone()) {
            next.cancel(false); // the exchange ended in between, and cancelled the previous one
        }
    }

    /** A piece of body only writes the time down: the alarm looks at what is left of the wait when it fires. */
    private void checkWaits() {
        Due due = nextDue();
        if (due == null) {
            return;
        }
        if (due.at() - timer.nanoTime() > 0) {
            setAlarm();
        } else if (response.completeExceptionally(new HttpTimeoutException(due.message()))) {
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
