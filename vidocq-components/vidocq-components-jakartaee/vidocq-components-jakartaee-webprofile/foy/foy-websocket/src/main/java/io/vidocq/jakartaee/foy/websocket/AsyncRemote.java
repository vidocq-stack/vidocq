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
package io.vidocq.jakartaee.foy.websocket;

import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.EncodeException;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The asynchronous remote of a session (WEBSOCKET.md section 5.4). Sends join a FIFO that one
 * virtual thread drains, started when a send finds no thread draining and ended when the queue is
 * empty: sends are never reordered nor written at once, and each {@link SendHandler} hears the
 * result of its own send, on that thread, with the application's class loader as context loader.
 *
 * <p>With a send timeout, a send not written that long after it was queued fails its result with a
 * {@link SocketTimeoutException} and closes the session with 1001, which {@code Endpoint.onClose} hears as
 * 1006, {@code "send timeout"}: the container closed it (Jakarta WebSocket 2.2 section 2.1.5). The sends waiting
 * behind it fail at once, and so does every later one, without waiting for the close to get past the write in
 * progress. When the session closes, every queued send fails; a send queued afterwards fails at once.
 *
 * <p>The sends waiting behind the one being written are bounded ({@link SessionLimits}): a send beyond the most
 * sends or the most bytes fails with an {@link IOException}, the sends that wait fail with it, and the session closes
 * with 1001, {@code "send queue full"} (BUG-20261210-12): its peer does not read what it is sent. A send is always
 * accepted when nothing waits, whatever its size. The bytes that wait in all the sessions of the container are bounded
 * too ({@link SendBudget}, BUG-20261219-48): a send beyond that bound closes the same way the session that holds the
 * most, another one when it holds more than this one.
 */
final class AsyncRemote extends FoySession.Remote implements RemoteEndpoint.Async {

    private static final System.Logger LOG = System.getLogger(AsyncRemote.class.getName());
    /** The longest timeout applied, about 73 years, so the deadline arithmetic cannot overflow. */
    private static final long MAX_TIMEOUT_NANOS = Long.MAX_VALUE / 4;

    private final Queue<Send> queue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean();
    /** What {@link #sessionClosed} runs after the last send, until it runs. */
    private final AtomicReference<Runnable> afterLastSend = new AtomicReference<>();
    private final AtomicLong sendIds = new AtomicLong();
    /** The sends in {@link #queue}, and the bytes they hold. */
    private final AtomicInteger queuedSends = new AtomicInteger();
    private final AtomicLong queuedBytes = new AtomicLong();
    private final int maxQueuedSends;
    private final long maxQueuedBytes;
    private final SendBudget budget;
    private volatile long sendTimeout;
    private volatile boolean closed;

    /**
     * @param sendTimeout the container's default send timeout, in milliseconds; {@code 0} or less for none
     * @param limits      the most sends, and bytes, that wait behind the one being written
     * @param budget      the bytes that wait in all the sessions of the container
     */
    AsyncRemote(FoySession session, long sendTimeout, SessionLimits limits, SendBudget budget) {
        super(session);
        this.sendTimeout = sendTimeout;
        this.maxQueuedSends = limits.maxQueuedSends();
        this.maxQueuedBytes = limits.maxQueuedBytes();
        this.budget = budget;
    }

    /** The bytes the sends that wait hold. */
    long queuedBytes() {
        return queuedBytes.get();
    }

    @Override
    public long getSendTimeout() {
        return sendTimeout;
    }

    /** The timeout of the sends queued from now on, in milliseconds; {@code 0} or less for none. */
    @Override
    public void setSendTimeout(long timeoutmillis) {
        sendTimeout = timeoutmillis;
    }

    @Override
    public void sendText(String text, SendHandler handler) {
        enqueue(FoySession.Frame.text(text), weight(text), handler);
    }

    @Override
    public Future<Void> sendText(String text) {
        return enqueue(FoySession.Frame.text(text), weight(text));
    }

    @Override
    public Future<Void> sendBinary(ByteBuffer data) {
        return enqueue(FoySession.Frame.binary(data), weight(data));
    }

    @Override
    public void sendBinary(ByteBuffer data, SendHandler handler) {
        enqueue(FoySession.Frame.binary(data), weight(data), handler);
    }

    /** As {@link BasicRemote#sendObject(Object)}, encoded on the calling thread; a failure to encode fails the future. */
    @Override
    public Future<Void> sendObject(Object data) {
        try {
            Object message = session.encode(data);
            return enqueue(FoySession.Frame.of(message), weight(message));
        } catch (EncodeException | IOException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /**
     * As {@link BasicRemote#sendObject(Object)}, encoded on the calling thread; a failure to encode is the handler's
     * result.
     */
    @Override
    public void sendObject(Object data, SendHandler handler) {
        FoySession.required(handler, "send handler");
        try {
            Object message = session.encode(data);
            enqueue(FoySession.Frame.of(message), weight(message), handler);
        } catch (EncodeException | IOException e) {
            session.inRequestContext(() -> handler.onResult(new SendResult(session, e)));
        }
    }

    /** The bytes a {@code String} or a {@code ByteBuffer} holds while it waits, a character of text counting as one. */
    private static long weight(Object message) {
        return message instanceof String text ? text.length() : ((ByteBuffer) message).remaining();
    }

    /**
     * The session closed: every queued send fails, and so does every later one. {@code last} runs once, after the
     * result of the send in progress, on the thread that writes it, or here when there is none.
     */
    void sessionClosed(Runnable last) {
        closed = true;
        failQueued();
        afterLastSend.set(last);
        runAfterLastSend();
    }

    /** Called by the close and by each drainer that ends: the first that finds the close and no drainer runs it. */
    private void runAfterLastSend() {
        if (draining.get()) {
            return;
        }
        Runnable last = afterLastSend.getAndSet(null);
        if (last != null) {
            session.inRequestContext(last);
        }
    }

    private Future<Void> enqueue(FoySession.Frame frame, long weight) {
        var future = new CompletableFuture<Void>();
        enqueue(frame, weight, result -> {
            if (result.isOK()) {
                future.complete(null);
            } else {
                future.completeExceptionally(result.getException());
            }
        });
        return future;
    }

    private void enqueue(FoySession.Frame frame, long weight, SendHandler handler) {
        FoySession.required(handler, "send handler");
        var send = new Send(sendIds.incrementAndGet(), frame, handler, sendTimeout, weight);
        if (!fits(send)) {
            overflow(send);
            return;
        }
        queue.add(send);
        if (closed) {
            failQueued();
        } else if (draining.compareAndSet(false, true)) {
            startDrainer();
        }
    }

    /**
     * Counts {@code send} among those that wait, unless it would take them beyond a bound, of this session or of the
     * container, while another send waits already; then it is not counted.
     */
    private boolean fits(Send send) {
        int sends = queuedSends.incrementAndGet();
        long bytes = queuedBytes.addAndGet(send.weight);
        budget.take(send.weight);
        boolean beyond = (maxQueuedSends > 0 && sends > maxQueuedSends) || (maxQueuedBytes > 0 && bytes > maxQueuedBytes);
        if (sends > 1 && (beyond || !budget.holds(this))) {
            left(send);
            return false;
        }
        return true;
    }

    /** {@code send} no longer waits. */
    private void left(Send send) {
        queuedSends.decrementAndGet();
        queuedBytes.addAndGet(-send.weight);
        budget.giveBack(send.weight);
    }

    /** The next send that waits, no longer counted, or {@code null}. */
    private Send next() {
        Send send = queue.poll();
        if (send != null) {
            left(send);
        }
        return send;
    }

    /**
     * {@code send} found the queue full: it fails, and so do the sends that wait and every later one; the session
     * closes on a thread of its own, since the close waits for the write in progress, which the peer holds.
     */
    private void overflow(Send send) {
        closed = true;
        send.complete(new IOException("The asynchronous send queue of the WebSocket session " + session.getId()
                + " is full: its peer does not read what it is sent"));
        shed();
    }

    /**
     * The sends of this session hold too much: they fail, and so does every later one, which gives their bytes back
     * at once; the session closes with 1001, {@code "send queue full"}, on a thread of its own.
     */
    void shed() {
        closed = true;
        failQueued();
        session.applicationThread("foy-websocket-close-",
                () -> session.closeByContainer(new CloseReason(CloseCodes.GOING_AWAY, "send queue full"))).start();
    }

    private void startDrainer() {
        session.applicationThread("foy-websocket-send-", this::drain).start();
    }

    /**
     * The drainer: writes the queued sends in order, and ends when the queue is empty, or when a
     * {@link SendHandler} throws an {@code Error}, which propagates once the next drainer is started.
     */
    private void drain() {
        try {
            for (Send send = next(); send != null; send = next()) {
                write(send);
            }
        } finally {
            draining.set(false);
            // A send queued after the last poll, while this thread still held the flag, started no
            // other thread, nor did the sends behind a SendHandler that threw: start one for them.
            if (!queue.isEmpty() && draining.compareAndSet(false, true)) {
                startDrainer();
            }
            runAfterLastSend();
        }
    }

    private void write(Send send) {
        SessionTimer timer = session.timer();
        if (send.timeoutMillis > 0) {
            timer.sendDeadline(send.id, send.deadline, () -> expire(send));
        }
        Exception failure = null;
        try {
            session.writeMessage(send.frame);
        } catch (IOException | RuntimeException e) {
            failure = e;
        } finally {
            if (send.timeoutMillis > 0) {
                timer.sendDone(send.id);
            }
        }
        send.complete(failure);
    }

    /**
     * On the timer's thread: the send still being written fails, then the sends that wait and every later one, at
     * once: the close that follows waits for the write in progress. The session closes, also when a
     * {@link SendHandler} throws an {@code Error}.
     */
    private void expire(Send send) {
        if (!send.claim()) {
            return;
        }
        closed = true;
        try {
            send.deliver(new SocketTimeoutException("The send was not written within its timeout of "
                    + send.timeoutMillis + " ms"));
            failQueued();
        } finally {
            session.closeByContainer(new CloseReason(CloseCodes.GOING_AWAY, "send timeout"));
        }
    }

    private void failQueued() {
        for (Send send = next(); send != null; send = next()) {
            send.complete(new IOException("The WebSocket session " + session.getId() + " is closed"));
        }
    }

    /** One queued send; its result is delivered once, by the first of the drainer, the timer and the close. */
    private final class Send {
        private final long id;
        private final FoySession.Frame frame;
        private final SendHandler handler;
        private final long timeoutMillis;
        /** The {@link System#nanoTime()} instant of the timeout, when there is one. */
        private final long deadline;
        /** The bytes it holds while it waits. */
        private final long weight;
        private final AtomicBoolean done = new AtomicBoolean();

        Send(long id, FoySession.Frame frame, SendHandler handler, long timeoutMillis, long weight) {
            this.id = id;
            this.frame = frame;
            this.handler = handler;
            this.timeoutMillis = timeoutMillis;
            this.weight = weight;
            this.deadline = timeoutMillis > 0
                    ? System.nanoTime() + Math.min(TimeUnit.MILLISECONDS.toNanos(timeoutMillis), MAX_TIMEOUT_NANOS)
                    : 0;
        }

        /**
         * Delivers the result, unless it was delivered already.
         *
         * @param failure the failure, {@code null} for a send written
         */
        void complete(Exception failure) {
            if (claim()) {
                deliver(failure);
            }
        }

        /** Whether this call is the one that delivers the result: true once only. */
        boolean claim() {
            return done.compareAndSet(false, true);
        }

        /**
         * Hands the result to the handler, once {@link #claim()} returned {@code true}; an exception from
         * the handler is logged, an {@code Error} propagates.
         */
        void deliver(Exception failure) {
            try {
                var result = failure == null ? new SendResult(session) : new SendResult(session, failure);
                session.inRequestContext(() -> handler.onResult(result));
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, () -> "A SendHandler of the WebSocket session "
                        + session.getId() + " threw", e);
            }
        }
    }
}
