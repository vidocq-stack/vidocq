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
package io.vidocq.jakartaee.cassini.internal.sse;

import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.SseBroadcaster;
import jakarta.ws.rs.sse.SseEventSink;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Cassini implementation of {@link SseBroadcaster}. In-memory, single-process.
 *
 * <p>Each subscriber has a queue of its own, which a virtual thread sends in order while it holds events: a broadcast
 * queues the event for every subscriber and returns at once, so a client that keeps its connection open and reads
 * nothing holds neither the thread that broadcasts nor the delivery to the other subscribers. A subscriber is dropped,
 * reported to the error listeners, closed and reported to the close listeners when {@value #DEFAULT_MAX_QUEUED} events
 * already wait for it, or when one send to it has been blocked for {@value #DEFAULT_TIMEOUT_MILLIS} ms: the system
 * properties {@value #MAX_QUEUED} and {@value #TIMEOUT} change the bounds. Up to 0.5.0 the broadcaster sent to each
 * subscriber in turn, on the caller's thread, and one client that read nothing stopped the delivery to all
 * (vidocq-security-scans#138, scan finding {@code 20261203-F15}).</p>
 */
public final class CassiniSseBroadcaster implements SseBroadcaster {

    /** The system property that bounds the events waiting for one subscriber. */
    static final String MAX_QUEUED = "io.vidocq.cassini.sse.broadcastQueue";
    /** Default of {@link #MAX_QUEUED}. */
    static final int DEFAULT_MAX_QUEUED = 1_024;
    /** The system property that bounds, in milliseconds, how long one send to a subscriber may stay blocked. */
    static final String TIMEOUT = "io.vidocq.cassini.sse.broadcastTimeout";
    /** Default of {@link #TIMEOUT}. */
    static final int DEFAULT_TIMEOUT_MILLIS = 30_000;

    private static final System.Logger LOG = System.getLogger(CassiniSseBroadcaster.class.getName());
    private static final String THREAD_NAME = "cassini-sse-broadcast";
    /** Keeps the bound of a send: one thread, a task per send that is cancelled once it is over. */
    private static final java.util.concurrent.ScheduledThreadPoolExecutor WATCHDOG = watchdog();

    private static java.util.concurrent.ScheduledThreadPoolExecutor watchdog() {
        // A virtual thread, as every thread of Cassini: it is a daemon, and stops no JVM from ending.
        var executor = new java.util.concurrent.ScheduledThreadPoolExecutor(1,
                Thread.ofVirtual().name("cassini-sse-watchdog").factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<SseEventSink>> closeListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<BiConsumer<SseEventSink, Throwable>> errorListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final int maxQueued = positive(MAX_QUEUED, DEFAULT_MAX_QUEUED);
    private final int timeoutMillis = positive(TIMEOUT, DEFAULT_TIMEOUT_MILLIS);
    private final long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);

    private static int positive(String property, int defaultValue) {
        Integer configured = Integer.getInteger(property);
        return configured == null || configured <= 0 ? defaultValue : configured;
    }

    /** Once closed, every method but close throws IllegalStateException (SseBroadcaster contract). */
    private void requireOpen() {
        if (closed.get()) throw new IllegalStateException("Broadcaster closed");
    }

    @Override
    public void register(SseEventSink subscriber) {
        requireOpen();
        subscribers.add(new Subscriber(subscriber));
    }

    /**
     * Queues the event for every subscriber, and drops those that are too far behind or blocked too long. The stage
     * completes once every subscriber has been sent the event, has failed to take it, or has been dropped; it never
     * completes exceptionally: the error listeners hear of a failure.
     */
    @Override
    public CompletionStage<?> broadcast(OutboundSseEvent event) {
        requireOpen();
        long now = System.nanoTime();
        List<CompletableFuture<Void>> deliveries = new ArrayList<>();
        for (Subscriber subscriber : subscribers) {
            if (subscriber.blockedFor(now) > timeoutNanos) {
                end(subscriber, Ending.DROPPED, blocked());
                continue;
            }
            CompletableFuture<Void> delivery = subscriber.offer(event);
            if (delivery == null) {
                end(subscriber, Ending.DROPPED, new IOException("SSE subscriber dropped: " + maxQueued
                        + " events already wait for it (system property " + MAX_QUEUED + ")"));
            } else {
                deliveries.add(delivery);
            }
        }
        return CompletableFuture.allOf(deliveries.toArray(CompletableFuture[]::new));
    }

    private IOException blocked() {
        return new IOException("SSE subscriber dropped: a send to it has been blocked for more than " + timeoutMillis
                + " ms (system property " + TIMEOUT + ")");
    }

    private IOException unsentAtClose() {
        return new IOException("SSE subscriber dropped: the events broadcast before the broadcaster closed were not"
                + " sent to it within " + timeoutMillis + " ms (system property " + TIMEOUT + ")");
    }

    @Override
    public void onClose(Consumer<SseEventSink> onClose) {
        requireOpen();
        closeListeners.add(onClose);
    }

    @Override
    public void onError(BiConsumer<SseEventSink, Throwable> onError) {
        requireOpen();
        errorListeners.add(onError);
    }

    /** Equivalent to {@code close(true)}. */
    @Override
    public void close() {
        close(true);
    }

    /**
     * Closes the broadcaster; the registered sinks are closed only when {@code cascading} (CASSINI-030), each once
     * the events broadcast before are sent to it. The call waits for that {@value #DEFAULT_TIMEOUT_MILLIS} ms at most
     * ({@value #TIMEOUT}); a subscriber still blocked then is dropped as {@link #broadcast} drops it. Without
     * {@code cascading}, the events already queued are still sent, and the sinks stay open. A second call has no
     * effect.
     */
    @Override
    public void close(boolean cascading) {
        if (!closed.compareAndSet(false, true)) return;
        List<Subscriber> registered = List.copyOf(subscribers);
        subscribers.clear();
        if (!cascading) return;
        registered.forEach(Subscriber::closeOnceSent);
        long deadline = System.nanoTime() + timeoutNanos;
        for (Subscriber subscriber : registered) {
            try {
                subscriber.ended.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException _) {
                end(subscriber, Ending.DROPPED, unsentAtClose());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                end(subscriber, Ending.DROPPED, unsentAtClose());
            } catch (ExecutionException _) {
                // never: the future of an ending is only ever completed normally
            }
        }
    }

    /** How a subscriber leaves the broadcaster. */
    private enum Ending {
        /** The sink is closed already: by the application, or because the client went away. */
        LEFT,
        /** Cascading close: the sink is closed on the thread that ends it. */
        CLOSED,
        /** Too far behind or blocked: the sink is closed on a thread of its own, since closing may block too. */
        DROPPED
    }

    /**
     * Ends a subscriber once: no more events for it, the listeners told, then the stages of the events it had not
     * taken completed.
     */
    private void end(Subscriber subscriber, Ending how, Throwable cause) {
        List<Delivery> abandoned = new ArrayList<>();
        if (!subscriber.stop(abandoned)) return;
        subscribers.remove(subscriber);
        SseEventSink sink = subscriber.sink;
        if (cause != null) reportError(sink, cause);
        switch (how) {
            case CLOSED -> closeQuietly(sink);
            case DROPPED -> Thread.ofVirtual().name(THREAD_NAME).start(() -> closeQuietly(sink));
            case LEFT -> { /* closed already */ }
        }
        for (var listener : closeListeners) {
            try {
                listener.accept(sink);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "An SSE broadcaster close listener failed", e);
            }
        }
        abandoned.forEach(delivery -> delivery.done().complete(null));
        subscriber.ended.complete(null);
    }

    private void reportError(SseEventSink sink, Throwable cause) {
        for (var listener : errorListeners) {
            try {
                listener.accept(sink, cause);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "An SSE broadcaster error listener failed", e);
            }
        }
    }

    private static void closeQuietly(SseEventSink sink) {
        try {
            sink.close();
        } catch (Exception _) {
            // a sink that fails to close is dropped all the same
        }
    }

    /** An event queued for one subscriber, and the future that completes once it is handled. */
    private record Delivery(OutboundSseEvent event, CompletableFuture<Void> done) {}

    /** One registered sink: its queue, and the state of the thread that sends it. Guarded by {@link #lock}. */
    private final class Subscriber {
        final SseEventSink sink;
        /** Completes once the subscriber has left the broadcaster. */
        final CompletableFuture<Void> ended = new CompletableFuture<>();
        private final ReentrantLock lock = new ReentrantLock();
        private final ArrayDeque<Delivery> queue = new ArrayDeque<>();
        /** The delivery being sent, or null. */
        private Delivery current;
        /** {@link System#nanoTime()} when {@link #current} started. */
        private long currentStart;
        /** Ends the subscriber when {@link #current} is still blocked after the timeout. */
        private java.util.concurrent.ScheduledFuture<?> watchdog;
        /** A virtual thread sends the queue. */
        private boolean sending;
        /** Cascading close: close the sink once the queue is sent. */
        private boolean closeWhenSent;
        /** Left the broadcaster: no more events. */
        private boolean stopped;

        Subscriber(SseEventSink sink) {
            this.sink = sink;
        }

        /** How long the current send has been blocked, in nanoseconds; 0 when none runs. */
        long blockedFor(long now) {
            lock.lock();
            try {
                return current == null ? 0 : now - currentStart;
            } finally {
                lock.unlock();
            }
        }

        /** Queues the event; null when the queue is full. */
        CompletableFuture<Void> offer(OutboundSseEvent event) {
            lock.lock();
            try {
                if (stopped) return CompletableFuture.completedFuture(null);
                if (queue.size() >= maxQueued) return null;
                var delivery = new Delivery(event, new CompletableFuture<>());
                queue.add(delivery);
                startSending();
                return delivery.done();
            } finally {
                lock.unlock();
            }
        }

        void closeOnceSent() {
            lock.lock();
            try {
                if (stopped) return;
                closeWhenSent = true;
                startSending();
            } finally {
                lock.unlock();
            }
        }

        /** Holding the lock. */
        private void startSending() {
            if (!sending) {
                sending = true;
                Thread.ofVirtual().name(THREAD_NAME).start(this::send);
            }
        }

        /**
         * Marks the subscriber stopped and moves the deliveries it had not finished to {@code abandoned}; false when
         * it was stopped already.
         */
        boolean stop(List<Delivery> abandoned) {
            lock.lock();
            try {
                if (stopped) return false;
                stopped = true;
                cancelWatchdog();
                abandoned.addAll(queue);
                if (current != null) abandoned.add(current);
                queue.clear();
                return true;
            } finally {
                lock.unlock();
            }
        }

        private boolean isStopped() {
            lock.lock();
            try {
                return stopped;
            } finally {
                lock.unlock();
            }
        }

        /** The body of the sending thread: the queue in order, then the close a cascading close asked for. */
        private void send() {
            for (Delivery delivery = next(); delivery != null; delivery = next()) {
                deliver(delivery);
            }
        }

        /** The next delivery, or null when the queue is sent or the subscriber stopped: the thread ends then. */
        private Delivery next() {
            boolean close;
            lock.lock();
            try {
                cancelWatchdog();
                current = stopped ? null : queue.poll();
                if (current != null) {
                    currentStart = System.nanoTime();
                    Delivery started = current;
                    // A send that blocks holds its thread, and nothing else would end it: the bound is kept by a timer.
                    watchdog = WATCHDOG.schedule(() -> Thread.ofVirtual().name(THREAD_NAME).start(() -> expire(started)),
                            timeoutNanos, TimeUnit.NANOSECONDS);
                    return current;
                }
                sending = false;
                close = closeWhenSent && !stopped;
            } finally {
                lock.unlock();
            }
            if (close) end(this, Ending.CLOSED, null);
            return null;
        }

        /** Holding the lock. */
        private void cancelWatchdog() {
            if (watchdog != null) {
                watchdog.cancel(false);
                watchdog = null;
            }
        }

        /** The send of {@code delivery} has lasted the timeout: the subscriber is dropped if it is still blocked. */
        private void expire(Delivery delivery) {
            boolean stillBlocked;
            lock.lock();
            try {
                stillBlocked = current == delivery && !stopped;
            } finally {
                lock.unlock();
            }
            if (stillBlocked) end(this, Ending.DROPPED, blocked());
        }

        private void deliver(Delivery delivery) {
            try {
                CompletableFuture<Object> sent = new CompletableFuture<>();
                sink.send(delivery.event()).whenComplete((result, failure) -> {
                    if (failure == null) sent.complete(result);
                    else sent.completeExceptionally(failure);
                });
                sent.join();
            } catch (RuntimeException e) {
                Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
                // a subscriber dropped while its send was blocked has been reported already
                if (!isStopped()) reportError(sink, cause);
            }
            if (sink.isClosed()) end(this, Ending.LEFT, null);
            delivery.done().complete(null);
        }
    }
}
