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
package io.vidocq.transport.chappe.http.h2;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.http.internal.Causes;

/**
 * HTTP/2 stream state — lifecycle, flow control, request construction.
 */
public final class Http2Stream {

    public enum State {
        IDLE,
        OPEN,
        HALF_CLOSED_LOCAL,
        HALF_CLOSED_REMOTE,
        CLOSED
    }

    private final int streamId;
    private volatile State state;
    private final HttpRequestImpl request;

    // Flow control (atomic for thread-safe concurrent access)
    private final AtomicInteger recvWindow;
    private final AtomicInteger sendWindow;
    private final ReentrantLock sendLock = new ReentrantLock();
    private final Condition sendWindowAvailable = sendLock.newCondition();

    // Stream receive window, credited back as the request body is consumed (CHAPPE-024)
    private final int windowUpdateThreshold;
    private final AtomicInteger consumedSinceUpdate = new AtomicInteger();
    private final IntConsumer windowCredit;

    // The request body bytes queued for the reader and not consumed yet, padding excluded; RELEASED once the stream is
    // over or its body rejected. Each of them holds a byte of the connection receive window until the reader consumes
    // it, or the stream releases it: connectionCredit gives the bytes back to that window.
    private static final int RELEASED = -1;
    private final AtomicInteger unreadBytes = new AtomicInteger();
    private final AtomicReference<IntConsumer> connectionCredit = new AtomicReference<>(_ -> {});

    /**
     * What {@link #offerData} returns for a frame that does not fit in the request body budget: nothing was queued,
     * and the connection resets the stream.
     */
    static final int OVER_BUDGET = -1;

    // The budget the queued and unread request body bytes are charged to, with the key of the client address: the
    // bytes counted in unreadBytes are charged, and given back as they are read or released.
    private record BodyBudget(Http2RequestBodyBudget budget, Object peer) {}

    private final AtomicReference<BodyBudget> bodyBudget = new AtomicReference<>();

    // Held from a reset's cancellation to its RST_STREAM, and by a WINDOW_UPDATE write: none follows
    // the RST_STREAM (RFC 9113 §5.1)
    private final ReentrantLock resetLock = new ReentrantLock();
    private volatile boolean resetSent;

    // Bound on the wait for the next DATA frame; cleared for a gRPC stream (ruling F-04, CHAPPE-024)
    private volatile Duration bodyReadTimeout;

    // Header-block accumulation (HEADERS + CONTINUATION)
    private ByteArrayOutputStream headerBlockAccumulator;

    // END_STREAM flag from HEADERS frame (stored for completeHeaders after CONTINUATION)
    private volatile boolean headersEndStream;

    // Current header-accumulation phase: initial vs trailers.
    // RFC 9113 §8.1 — a stream may receive a second HEADERS frame after DATA:
    // those are trailers and must not contain pseudo-headers.
    private volatile boolean inTrailers;

    // Data queue for body
    private final LinkedBlockingQueue<ByteBuffer> dataQueue;
    private volatile boolean endStreamReceived;
    private volatile boolean cancelled;

    // Request body limit (maxRequestSize) and its race with the response (CHAPPE-025). The DATA of a
    // stream passes the limit before or after the router chose its handler: until the reader, the
    // response or the gRPC route decides, a body over the limit stays BODY_OVER_LIMIT, still buffered
    // (the stream window bounds it).
    private static final int RESPONSE_PENDING = 0;
    private static final int RESPONSE_STARTED = 1;
    private static final int BODY_OVER_LIMIT = 2;
    private static final int BODY_TOO_LARGE = 3;
    private static final int BODY_LIMIT_EXEMPT = 4;
    private final AtomicInteger bodyPhase = new AtomicInteger(RESPONSE_PENDING);
    private volatile long bodyLimit = Long.MAX_VALUE;
    private long bodyBytesReceived; // connection thread only

    public Http2Stream(int streamId, int initialRecvWindow, int initialSendWindow) {
        this(streamId, initialRecvWindow, initialSendWindow, null, _ -> {});
    }

    /**
     * @param bodyReadTimeout bound on a request body read waiting for the next DATA frame
     *     ({@code null}, zero or negative: no bound)
     * @param windowCredit sends a stream WINDOW_UPDATE of the given increment, once the request body
     *     reader consumed that many bytes
     */
    public Http2Stream(
            int streamId,
            int initialRecvWindow,
            int initialSendWindow,
            Duration bodyReadTimeout,
            IntConsumer windowCredit) {
        this(
                streamId,
                initialRecvWindow,
                initialSendWindow,
                bodyReadTimeout,
                windowCredit,
                new LinkedBlockingQueue<>());
    }

    /** With a given body queue, for the tests that interleave the connection thread and the reader. */
    Http2Stream(
            int streamId,
            int initialRecvWindow,
            int initialSendWindow,
            Duration bodyReadTimeout,
            IntConsumer windowCredit,
            LinkedBlockingQueue<ByteBuffer> dataQueue) {
        this.dataQueue = dataQueue;
        this.streamId = streamId;
        this.state = State.IDLE;
        this.recvWindow = new AtomicInteger(initialRecvWindow);
        this.sendWindow = new AtomicInteger(initialSendWindow);
        this.windowUpdateThreshold = Math.max(1, initialRecvWindow / 2);
        this.bodyReadTimeout = bodyReadTimeout;
        this.windowCredit = windowCredit;
        this.request = new HttpRequestImpl();
        this.request.setVersion(HttpVersion.HTTP_2);
    }

    public int streamId() {
        return streamId;
    }

    public State state() {
        return state;
    }

    public HttpRequestImpl request() {
        return request;
    }

    // --- State transitions ---

    public void open() {
        state = State.OPEN;
    }

    public void halfCloseRemote() {
        state = (state == State.HALF_CLOSED_LOCAL) ? State.CLOSED : State.HALF_CLOSED_REMOTE;
    }

    public void halfCloseLocal() {
        state = (state == State.OPEN) ? State.HALF_CLOSED_LOCAL : State.CLOSED;
    }

    public void close() {
        state = State.CLOSED;
        releaseUnreadBytes();
    }

    /**
     * Marks the stream as cancelled by the peer (RST_STREAM) or by the end of its connection:
     * the response body being sent is released and a sender waiting for window is woken. A reader
     * of the request body is woken too, and fails: a cut body is not a complete one, so only a
     * received END_STREAM ends it cleanly.
     */
    public void cancel() {
        cancelKeepingResponseBody();
        releaseResponseBody();
    }

    /**
     * {@link #cancel() Cancels} the stream for its deadline: this endpoint ends it, no reset was sent or received.
     * Its handler is woken as by any cancel, but the call's final status may still go out, if the send windows hold
     * it without a wait, and the connection then ends the stream on the wire and keeps its id, so the frames the
     * client sent before it saw the end never fail the connection (BUG-20261213-09).
     */
    public void expire() {
        expired = true;
        cancel();
    }

    /** Whether the stream was {@link #expire() cancelled for its deadline}. */
    public boolean isExpired() {
        return expired;
    }

    private volatile boolean expired;

    /**
     * {@link #cancel() Cancels} the stream but leaves the release of its response body to the caller,
     * which runs {@link #releaseResponseBody()} once it holds no lock: {@link Body#release()} is
     * application code, and one that blocks must not stall the threads waiting on that lock.
     */
    void cancelKeepingResponseBody() {
        cancelled = true;
        dropQueuedBody();
        dataQueue.add(ByteBuffer.allocate(0)); // sentinel to unblock pollData(); not an END_STREAM
        close();
        sendLock.lock();
        try {
            sendWindowAvailable.signalAll();
        } finally {
            sendLock.unlock();
        }
        // A sender parked on the connection window waits on the connection's condition: whoever
        // cancels (the gRPC deadline watchdog included) wakes it too (BUG-20261203-19).
        Runnable listener = cancelListener.get();
        if (listener != null) listener.run();
    }

    // Wakes the connection-window waiters; set by a sender before it parks there. The canceller sets
    // cancelled then reads this, the sender sets this then reads cancelled: one sees the other.
    private final AtomicReference<Runnable> cancelListener = new AtomicReference<>();

    /** Runs {@code listener} on every later cancel of the stream. */
    void onCancel(Runnable listener) {
        cancelListener.set(listener);
    }

    /**
     * Records the response body this stream is sending, so a reset or the end of the connection
     * releases it. A stream already cancelled releases it at once.
     */
    public void attachResponseBody(Body body) {
        responseBody = body;
        if (cancelled) releaseResponseBody();
    }

    /** {@link Body#release() Releases} the attached response body, if any. Idempotent, never throws. */
    public void releaseResponseBody() {
        Body body = responseBody;
        if (body == null) return;
        try {
            body.release();
        } catch (RuntimeException _) {
            // best-effort: a release failure must not hide the exchange's outcome
        }
    }

    private volatile Body responseBody;

    public boolean isCancelled() {
        return cancelled;
    }

    // --- Flow control ---

    public int recvWindow() {
        return recvWindow.get();
    }

    public int sendWindow() {
        return sendWindow.get();
    }

    public void consumeRecvWindow(int delta) {
        recvWindow.addAndGet(-delta);
    }

    /**
     * Records {@code n} request body bytes the application consumed (or padding, which is never read)
     * and gives them back to the peer's stream window once half of it is pending. The window reopens
     * only as fast as the body is read, so the bytes buffered for a stream never exceed it (RFC 9113
     * §6.9, CHAPPE-024).
     */
    void bodyBytesConsumed(int n) {
        if (n <= 0 || endStreamReceived || cancelled || bodyTooLarge()) return;
        if (consumedSinceUpdate.addAndGet(n) < windowUpdateThreshold) return;
        int increment = consumedSinceUpdate.getAndSet(0);
        if (increment <= 0) return;
        recvWindow.addAndGet(increment);
        windowCredit.accept(increment);
    }

    /**
     * Sets what gives bytes back to the connection receive window: called with the number of request body bytes the
     * reader consumed, or that the stream dropped unread when it ended. Called by the connection before the stream
     * receives any DATA.
     */
    void connectionCredit(IntConsumer connectionCredit) {
        this.connectionCredit.set(connectionCredit);
    }

    /**
     * Sets the budget the request body bytes this stream queues and nobody reads yet are charged to, with the key of
     * the client address ({@code null} when it is unknown). Called by the connection before the stream receives any
     * DATA; a stream without one charges nothing.
     */
    void bodyBudget(Http2RequestBodyBudget budget, Object peer) {
        this.bodyBudget.set(new BodyBudget(budget, peer));
    }

    /** Charges {@code n} bytes to the budget; {@code false} when they do not fit. */
    private boolean chargeBudget(int n) {
        BodyBudget charged = bodyBudget.get();
        return charged == null || charged.budget().tryCharge(charged.peer(), n);
    }

    private void giveBudget(int n) {
        BodyBudget charged = bodyBudget.get();
        if (charged != null && n > 0) charged.budget().give(charged.peer(), n);
    }

    /**
     * Records {@code n} request body bytes the application read: they leave the queue, so they give their room back to
     * the connection receive window, whatever the state of the stream, then to the stream window as
     * {@link #bodyBytesConsumed} does. Bytes already released with the stream are not given back twice.
     */
    void bodyRead(int n) {
        int taken = takeUnread(n);
        if (taken > 0) connectionCredit.get().accept(taken);
        bodyBytesConsumed(n);
    }

    /** Takes up to {@code n} of the unread bytes; 0 once they were released. */
    private int takeUnread(int n) {
        while (true) {
            int unread = unreadBytes.get();
            if (unread < 0) return 0;
            int taken = Math.min(n, unread);
            if (unreadBytes.compareAndSet(unread, unread - taken)) {
                giveBudget(taken);
                return taken;
            }
        }
    }

    /** Adds {@code n} bytes to the unread ones; {@code false} once they were released. */
    private boolean addUnread(int n) {
        while (true) {
            int unread = unreadBytes.get();
            if (unread < 0) return false;
            if (unreadBytes.compareAndSet(unread, saturatedSum(unread, n))) return true;
        }
    }

    /**
     * The request body bytes still queued are dropped with the stream, or with its rejected body: they give their room
     * back to the connection receive window, once. Bytes queued later hold none: {@link #offerData} does not count them.
     */
    private void releaseUnreadBytes() {
        int unread = unreadBytes.getAndSet(RELEASED);
        if (unread > 0) {
            giveBudget(unread);
            connectionCredit.get().accept(unread);
        }
    }

    ReentrantLock resetLock() {
        return resetLock;
    }

    /**
     * Records that this endpoint sends RST_STREAM on the stream; called under {@link #resetLock()}.
     * {@code false} when one was already sent: a stream gets a single RST_STREAM (RFC 9113 §5.1).
     */
    boolean markResetSent() {
        if (resetSent) return false;
        resetSent = true;
        return true;
    }

    boolean isResetSent() {
        return resetSent;
    }

    // END_STREAM went out on the stream, or is about to under the frame writer's lock (BUG-20261211-06)
    private final AtomicBoolean endStreamSent = new AtomicBoolean();
    private final AtomicReference<Runnable> onEndStreamSent = new AtomicReference<>();

    /**
     * Where the stream's handler is counted by its connection (BUG-20261211-06): nowhere before it is dispatched,
     * among the running handlers once it is, among the handlers that run on after their stream closed once its
     * END_STREAM went out with a place free there, and nowhere again once its thread ended.
     */
    enum Place {
        NONE,
        RUNNING,
        TAIL,
        RELEASED
    }

    private final AtomicReference<Place> place = new AtomicReference<>(Place.NONE);

    /** Runs {@code listener} once END_STREAM is sent on the stream, before the frame is written. */
    void onEndStreamSent(Runnable listener) {
        onEndStreamSent.set(listener);
    }

    /**
     * Records that END_STREAM goes out on the stream, under the frame writer's lock and before the frame is written, so
     * the peer cannot see the stream end before this endpoint counts it ended. The first call runs the listener.
     */
    void endStreamSent() {
        if (!endStreamSent.compareAndSet(false, true)) return;
        Runnable listener = onEndStreamSent.get();
        if (listener != null) listener.run();
    }

    /** Whether END_STREAM was sent on the stream. */
    boolean isEndStreamSent() {
        return endStreamSent.get();
    }

    /** The stream's handler is dispatched: it takes a place among the running handlers. */
    void takePlace() {
        place.set(Place.RUNNING);
    }

    /** Moves the handler from the running handlers to those that run on after their stream closed, if it is there. */
    boolean moveToTail() {
        return place.compareAndSet(Place.RUNNING, Place.TAIL);
    }

    /** The handler's thread ended: it leaves the place it held, returned, once only. */
    Place releasePlace() {
        return place.getAndSet(Place.RELEASED);
    }

    // Set by the connection thread when the peer's RST_STREAM arrives
    private volatile boolean resetReceived;

    /** Records that the peer reset the stream (RST_STREAM received). */
    void markResetReceived() {
        resetReceived = true;
    }

    /**
     * Whether either side reset the stream: nothing but PRIORITY may then be sent on it (RFC 9113
     * §5.1, BUG-20261203-19). A cancel alone is not a reset: a gRPC deadline cancels its stream, then
     * still ends the call with its trailers.
     */
    boolean isReset() {
        return resetSent || resetReceived;
    }

    /** The bound on a body read waiting for the next DATA frame; {@code null} when unbounded. */
    Duration bodyReadTimeout() {
        return bodyReadTimeout;
    }

    /**
     * Sets the bound on a body read waiting for the next DATA frame. Called on the handler thread, in
     * the dispatch, once the router sent the call to a gRPC handler: that clears it (ruling F-04).
     */
    void bodyReadTimeout(Duration timeout) {
        this.bodyReadTimeout = timeout;
    }

    /**
     * Bounds the reads of the body that wait for the DATA of one gRPC message whose prefix arrived, or lifts the bound
     * ({@code null}): they may wait {@code timeout} in all while the message brings fewer than 1 KiB,
     * as a plain request body's reads do (BUG-20270101-103). A call between two messages waits
     * under {@linkplain #streamIdleTimeout(Duration) the idle bound} alone. Called by the reader of the body.
     */
    public void boundMessageRead(Duration timeout) {
        readStallNanos = 0;
        readSinceProgress = 0;
        messageReadBound = timeout != null;
        this.bodyReadTimeout = timeout;
    }

    /** Whether the body reads are bounded by {@link #boundMessageRead}, not by the body read timeout of a plain request. */
    boolean isMessageReadBound() {
        return messageReadBound;
    }

    private volatile boolean messageReadBound;

    /**
     * Takes {@code delta} bytes off the send window, unchecked. Chappe's senders no longer call it: they
     * {@link #reserveSendWindow reserve} the window before they write, so that concurrent senders never
     * spend the same bytes (BUG-20261204-06). Kept for compatibility.
     */
    public void consumeSendWindow(int delta) {
        sendWindow.addAndGet(-delta);
    }

    /**
     * Adds {@code delta} to the send window, checked and applied in one compare-and-set: a
     * WINDOW_UPDATE increment, or the change of the peer's SETTINGS_INITIAL_WINDOW_SIZE (negative when
     * it lowers it). A sender {@link #returnSendWindow giving back} a reservation may add to the window
     * at the same time, so a check and a later add could wrap it past 2^31-1 into a negative window
     * (BUG-20261204-06). Wakes a sender waiting for the window.
     *
     * @return {@code false}, the window unchanged, when the sum would leave the range of an int: past
     *     2^31-1 it is a FLOW_CONTROL_ERROR (RFC 9113 §6.9.1, §6.9.2)
     */
    boolean creditSendWindow(long delta) {
        while (true) {
            int window = sendWindow.get();
            long sum = window + delta;
            if (sum > Integer.MAX_VALUE || sum < Integer.MIN_VALUE) return false;
            if (sendWindow.compareAndSet(window, (int) sum)) {
                signalSendWindow();
                return true;
            }
        }
    }

    /**
     * Takes up to {@code max} bytes of the send window, at once, when it holds at least {@code floor}
     * (at least one byte): what the caller then writes, or gives back with {@link #returnSendWindow}.
     * Two senders on the stream never take the same bytes (BUG-20261204-06).
     *
     * @return the bytes taken; 0 when the window holds less than {@code floor}
     */
    int reserveSendWindow(int floor, int max) {
        int needed = Math.max(1, floor);
        while (true) {
            int window = sendWindow.get();
            if (window < needed) return 0;
            int taken = Math.min(window, max);
            if (sendWindow.compareAndSet(window, window - taken)) return taken;
        }
    }

    /**
     * Gives back {@code n} bytes {@link #reserveSendWindow reserved} and not sent, and wakes a sender
     * waiting for the window. Saturates at 2^31-1: the peer may have credited the window meanwhile.
     */
    void returnSendWindow(int n) {
        if (n <= 0) return;
        sendWindow.accumulateAndGet(n, Http2Stream::saturatedSum);
        signalSendWindow();
    }

    /** {@code a + b}, at most {@link Integer#MAX_VALUE}. */
    static int saturatedSum(int a, int b) {
        return (int) Math.min((long) a + b, Integer.MAX_VALUE);
    }

    public void incrementSendWindow(int delta) {
        sendWindow.addAndGet(delta);
        signalSendWindow();
    }

    private void signalSendWindow() {
        sendLock.lock();
        try {
            sendWindowAvailable.signalAll();
        } finally {
            sendLock.unlock();
        }
    }

    public ReentrantLock sendLock() {
        return sendLock;
    }

    public Condition sendWindowAvailable() {
        return sendWindowAvailable;
    }

    // --- Header-block accumulation ---

    public void beginHeaders(ByteBuffer fragment, boolean endStream) {
        this.headersEndStream = endStream;
        headerBlockAccumulator = new ByteArrayOutputStream(fragment.remaining() * 2);
        appendHeaderFragment(fragment);
    }

    /** Marks the next block as trailers (RFC 9113 §8.1). */
    public void markTrailers() {
        this.inTrailers = true;
    }

    public boolean inTrailers() {
        return inTrailers;
    }

    public void appendHeaderFragment(ByteBuffer fragment) {
        byte[] bytes = new byte[fragment.remaining()];
        fragment.get(bytes);
        headerBlockAccumulator.write(bytes, 0, bytes.length);
    }

    /** The size of the header block accumulated so far (HEADERS plus CONTINUATION fragments). */
    int headerBlockSize() {
        return headerBlockAccumulator == null ? 0 : headerBlockAccumulator.size();
    }

    public ByteBuffer completeHeaderBlock() {
        var result = ByteBuffer.wrap(headerBlockAccumulator.toByteArray());
        headerBlockAccumulator = null;
        return result;
    }

    public boolean headersEndStream() {
        return headersEndStream;
    }

    // --- Data (body) ---

    /**
     * The least capacity of a body buffer opened while unread bytes are queued: DATA frames that arrive faster than
     * they are read share buffers of at least this size, so a run of tiny frames costs a few queue entries, not one
     * per frame (BUG-20261210-92).
     */
    static final int COALESCED_BUFFER_SIZE = 4096;

    /**
     * Guards {@link #tail}, {@link #buffersQueued} and {@link #buffersTaken}: the connection thread appends to the
     * last queued buffer only while the reader has not taken it, and drops a frame of a rejected body; the reader
     * takes a buffer, then records it under this lock before it reads it.
     */
    private final ReentrantLock queueLock = new ReentrantLock();

    /** The last body buffer queued, in read mode; the connection thread appends to it while it is not taken. */
    private ByteBuffer tail;

    /** Body buffers queued and taken (or dropped with the body), in queue order; wake-up buffers not counted. */
    private long buffersQueued;

    private long buffersTaken;

    /** Body bytes were dropped, queued or not, as the stream was cancelled; under {@link #queueLock}, read freely. */
    private volatile boolean bodyDropped;

    /**
     * Queues a copy of the remaining bytes of {@code data}, which the caller may reuse once this returns. While the
     * reader has not taken the last buffer queued, the bytes go into its free room first, so DATA frames nobody reads
     * fill buffers of at least {@value #COALESCED_BUFFER_SIZE} bytes instead of taking one queue entry each: what a
     * stream buffers stays close to its window, in bytes and in entries (BUG-20261210-92). The bytes of a body
     * already rejected as too large are dropped (BUG-20261210-94). An empty buffer is queued as is: it only wakes the
     * reader up.
     *
     * @return the bytes queued that hold room of the connection receive window until the reader consumes them: the
     *     caller gives the others back at once; {@link #OVER_BUDGET} when the bytes do not fit in the request body
     *     budget, and nothing was queued
     */
    public int offerData(ByteBuffer data) {
        markActivity();
        if (!data.hasRemaining()) {
            dataQueue.add(ByteBuffer.allocate(0)); // a wake-up buffer: of no capacity, as pollData expects
            return 0;
        }
        queueLock.lock();
        try {
            // Rejected between the limit check of the connection thread and this call: the queue was cleared.
            if (bodyTooLarge()) return 0;
            // A cancelled stream stays in the connection's map until its handler returns, and the peer may go on
            // sending: a handler that is not reading keeps the queue reachable, so nothing more is queued.
            if (cancelled || requestDropped) {
                bodyDropped = true;
                return 0;
            }
            // Bytes queued for a stream whose unread bytes were released (a cancelled one the connection still feeds,
            // a gRPC call past its deadline) hold no room of the connection window: the caller gives it back.
            int queued = data.remaining();
            if (!chargeBudget(queued)) return OVER_BUDGET;
            int counted = addUnread(queued) ? queued : 0;
            if (counted == 0) giveBudget(queued);
            boolean unread = buffersTaken < buffersQueued;
            if (unread) appendToTail(data);
            if (!data.hasRemaining()) return counted;
            int size = data.remaining();
            ByteBuffer buffer = ByteBuffer.allocate(unread ? Math.max(size, COALESCED_BUFFER_SIZE) : size);
            buffer.put(data).flip();
            // .add() instead of .offer(): the queue is unbounded (LinkedBlockingQueue by default),
            // an add failure indicates an impossible state and must throw IllegalStateException
            dataQueue.add(buffer);
            tail = buffer;
            buffersQueued++;
            return counted;
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Drops the body buffers queued and unread, once the stream is cancelled: the handler's thread may run long past
     * it without reading, and what its stream queued stays reachable as long as it does. The reader of the body then
     * fails, even when END_STREAM came: what it would read is a cut body. Their room goes back to the connection
     * window with the stream's other unread bytes ({@link #close()}).
     */
    private void dropQueuedBody() {
        queueLock.lock();
        try {
            if (buffersTaken < buffersQueued) bodyDropped = true;
            dataQueue.clear();
            tail = null;
            buffersTaken = buffersQueued;
        } finally {
            queueLock.unlock();
        }
    }

    /** Set once the handler returned its response: the request body is no longer wanted, and nothing more is queued. */
    private volatile boolean requestDropped;

    /**
     * Drops the request body as soon as the handler returned its response, whether or not the response has ended:
     * what was queued and unread is dropped, its room given back to the connection receive window and to the request
     * body budget at once, and the DATA that still arrives is dropped as it comes. A reader of the body afterwards
     * fails, as for a cancelled stream. The stream itself lives on, to send its response.
     */
    void dropRequestBody() {
        queueLock.lock();
        try {
            requestDropped = true;
            dropQueuedBody();
        } finally {
            queueLock.unlock();
        }
        releaseUnreadBytes();
    }

    /** Whether body bytes were dropped because the stream was cancelled: the body can no longer be read whole. */
    boolean isBodyDropped() {
        return bodyDropped;
    }

    /** Moves into the free room of {@link #tail} as many bytes of {@code data} as fit; under {@link #queueLock}. */
    private void appendToTail(ByteBuffer data) {
        int end = tail.limit();
        int n = Math.min(tail.capacity() - end, data.remaining());
        if (n == 0) return;
        tail.limit(end + n);
        tail.put(end, data, data.position(), n);
        data.position(data.position() + n);
    }

    /** Records that the reader took a body buffer: the connection thread no longer appends to it. */
    private void bufferTaken() {
        queueLock.lock();
        try {
            buffersTaken++;
            if (buffersTaken >= buffersQueued) tail = null;
        } finally {
            queueLock.unlock();
        }
    }

    public void signalEndStream() {
        endStreamReceived = true;
        dataQueue.add(ByteBuffer.allocate(0)); // sentinel to unblock pollData()
    }

    /**
     * The next body chunk; {@code null} once the reader waited too long. With a body read timeout, the reader may
     * wait that long in all, over every wait, while the body brings fewer than {@link #MIN_PROGRESS_BYTES}: a body
     * sent a byte at a time, each byte just within the timeout, is cut (BUG-20261210-83). Without one (a gRPC call),
     * the wait ends once the stream saw no DATA either way for {@linkplain #streamIdleTimeout the idle timeout}
     * (BUG-20261210-84); without either, it has no bound. A buffer with bytes is recorded as taken before it is
     * returned: from then on only the reader touches it. Reader thread only.
     */
    ByteBuffer pollData() throws InterruptedException {
        Duration timeout = bodyReadTimeout;
        if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
            return pollMakingProgress(saturatedNanos(timeout));
        }
        long idle = streamIdleNanos;
        return taken(idle > 0 ? pollWhileActive(idle) : dataQueue.take());
    }

    /** Records {@code next}, when it is a body buffer, as taken by the reader; returns it. */
    private ByteBuffer taken(ByteBuffer next) {
        // A body buffer is never empty, a wake-up buffer always is: its capacity, fixed, tells them apart.
        if (next != null && next.capacity() > 0) bufferTaken();
        return next;
    }

    /** {@link #pollData} against a body read timeout of {@code budgetNanos}. */
    private ByteBuffer pollMakingProgress(long budgetNanos) throws InterruptedException {
        long left = budgetNanos - readStallNanos;
        long start = System.nanoTime();
        // Once the budget is spent, what is queued is still handed out: only a wait costs.
        ByteBuffer data = taken(left > 0 ? dataQueue.poll(left, TimeUnit.NANOSECONDS) : dataQueue.poll());
        readStallNanos += System.nanoTime() - start;
        if (data != null) {
            readSinceProgress += data.remaining();
            if (readSinceProgress >= MIN_PROGRESS_BYTES) {
                readSinceProgress = 0;
                readStallNanos = 0;
            }
        }
        return data;
    }

    /** {@link #pollData} until the stream was idle for {@code idleNanos}. */
    private ByteBuffer pollWhileActive(long idleNanos) throws InterruptedException {
        ByteBuffer data = null;
        long left = lastActivityNanos + idleNanos - System.nanoTime();
        while (data == null && left > 0) {
            data = dataQueue.poll(left, TimeUnit.NANOSECONDS);
            // A DATA frame sent meanwhile moved the stream: the wait goes on from it.
            left = lastActivityNanos + idleNanos - System.nanoTime();
        }
        return data != null ? data : dataQueue.poll();
    }

    /**
     * The bytes a stream must move, received by its body reader or sent by its response, before the time it waited
     * for its peer counts afresh: a body read waits at most {@code readTimeout} in all, and a response at most {@code
     * writeTimeout} in all for its stream send window, while it moves fewer (BUG-20261210-82, BUG-20261210-83). The
     * connection send window must be credited as much per {@code writeTimeout} while a response waits for it.
     */
    static final int MIN_PROGRESS_BYTES = 1_024;

    // Reader thread only: what the body reader waited, and received, since its body last made progress.
    private long readStallNanos;
    private long readSinceProgress;

    // Sending threads: what the response waited for its stream send window, and sent, since it last made progress.
    private final AtomicLong sendStallNanos = new AtomicLong();
    private final AtomicLong sentSinceProgress = new AtomicLong();
    // What the writes that went through without waiting forgave of those waits, since the response last made progress.
    private final AtomicLong forgivenStallNanos = new AtomicLong();
    // Whether the write under way waited for the stream send window.
    private final AtomicBoolean writeWaited = new AtomicBoolean();

    // When a DATA frame last went either way on the stream (System.nanoTime), and the idle bound of a stream that has
    // no body read timeout, in nanoseconds, 0 for none.
    private volatile long lastActivityNanos = System.nanoTime();
    private volatile long streamIdleNanos;
    // The failure of the read that found the stream idle, once one did.
    private final AtomicReference<SocketTimeoutException> idleTimeout = new AtomicReference<>();

    /**
     * Sets the idle bound of a stream that has no body read timeout: a gRPC call (BUG-20261210-84). Called on the
     * handler thread, in the dispatch, when the router sent the call to a gRPC handler.
     */
    void streamIdleTimeout(Duration timeout) {
        this.streamIdleNanos =
                timeout == null || timeout.isZero() || timeout.isNegative() ? 0 : saturatedNanos(timeout);
    }

    /** The idle bound of the stream; {@code null} when it has none. */
    Duration streamIdleTimeout() {
        long idle = streamIdleNanos;
        return idle > 0 ? Duration.ofNanos(idle) : null;
    }

    /**
     * Marks the stream as having moved no DATA either way for its {@linkplain #streamIdleTimeout idle timeout}, which
     * {@link #idleTimedOut()} then says: the gRPC call ends with {@code UNAVAILABLE}, not as a failure of the
     * application, then the stream is reset (BUG-20261210-84). It is not cancelled yet, so that the status, a DATA
     * frame in gRPC-Web, still goes out.
     *
     * @param failure what the read that found the stream idle throws; a later read that finds it idle again replaces it
     */
    void markIdleTimedOut(SocketTimeoutException failure) {
        idleTimeout.set(failure);
    }

    /** Whether the stream moved no DATA either way for its idle timeout, and its read failed for it. */
    public boolean idleTimedOut() {
        return idleTimeout.get() != null;
    }

    /**
     * Whether {@code failure} is, or is caused by, the failure of the read that found the stream idle: the call ended
     * for its idleness, not for a fault of the application that came after (BUG-20261210-84).
     */
    public boolean endedByIdleTimeout(Throwable failure) {
        SocketTimeoutException idle = idleTimeout.get();
        return idle != null && Causes.holds(failure, idle);
    }

    /** A DATA frame went out on the stream, or came in: it is not idle. */
    void markActivity() {
        lastActivityNanos = System.nanoTime();
    }

    /** The response waited {@code nanos} for its stream send window: the write under way did not go through whole. */
    void sendWaited(long nanos) {
        sendStallNanos.addAndGet(nanos);
        writeWaited.set(true);
    }

    /**
     * How long the response may still wait for its stream send window, for a budget of {@code budgetNanos} ({@code
     * writeTimeout}): the budget, less what it waited since its last write that went through without waiting, and
     * less what the writes that went through forgave past one more budget since it last sent {@link
     * #MIN_PROGRESS_BYTES}. So it waits at most the budget at a time, and twice the budget in all per 1 KiB sent,
     * however its writes alternate between waiting and not (BUG-20261210-82, BUG-20261216-20).
     */
    long sendStallLeft(long budgetNanos) {
        long forgivenPastBudget = Math.max(0, forgivenStallNanos.get() - budgetNanos);
        return budgetNanos - sendStallNanos.get() - forgivenPastBudget;
    }

    /**
     * The response sent {@code n} bytes; {@code writeDone} when that ends a write of the application. Progress, which
     * clears every wait, is {@link #MIN_PROGRESS_BYTES} sent since the last progress. A write done that never waited
     * for the stream window starts a new wait, so that a stream that only stalls now and then (Server-Sent Events) is
     * not cut, but the waits it forgives add up until the next progress and count once past a budget (see {@link
     * #sendStallLeft}): a window opened just enough for every other write to go through used to start a new wait at
     * each of them (BUG-20261216-20), and small writes that each wait for a window opened a few bytes at a time add
     * their waits up (BUG-20261210-82).
     */
    void sent(int n, boolean writeDone) {
        markActivity();
        boolean doneWithoutWaiting = writeDone && !writeWaited.getAndSet(false);
        if (sentSinceProgress.addAndGet(n) >= MIN_PROGRESS_BYTES) {
            sentSinceProgress.set(0);
            sendStallNanos.set(0);
            forgivenStallNanos.set(0);
        } else if (doneWithoutWaiting) {
            forgivenStallNanos.addAndGet(sendStallNanos.getAndSet(0));
        }
    }

    /** Longest wait applied, about 73 years: the saturation HTTP/1.1 applies too (CHAPPE-022). */
    private static final long MAX_TIMEOUT_NANOS = Long.MAX_VALUE / 4;

    /** {@code timeout} in nanoseconds, saturated at {@link #MAX_TIMEOUT_NANOS}. */
    private static long saturatedNanos(Duration timeout) {
        try {
            return Math.min(timeout.toNanos(), MAX_TIMEOUT_NANOS);
        } catch (ArithmeticException _) {
            return MAX_TIMEOUT_NANOS;
        }
    }

    boolean isEndStreamReceived() {
        return endStreamReceived;
    }

    boolean isDataQueueEmpty() {
        return dataQueue.isEmpty();
    }

    // --- Declared content-length (RFC 9113 §8.1.1, BUG-20261210-34); connection thread only ---

    private long declaredLength = -1;
    private long dataReceived;

    /** Records the request's {@code content-length}, -1 when it declares none. */
    void declaredLength(long length) {
        this.declaredLength = length;
    }

    /**
     * Counts {@code n} DATA bytes received (padding excluded) and tells whether the body still agrees with the
     * declared {@code content-length}: no more than it, and all of it once the request ends ({@code endStream}). A
     * request that declares none always agrees.
     */
    boolean agreesWithDeclaredLength(int n, boolean endStream) {
        dataReceived += n;
        if (declaredLength < 0) return true;
        return endStream ? dataReceived == declaredLength : dataReceived <= declaredLength;
    }

    // --- Request body limit (CHAPPE-025) ---

    void bodyLimit(long limit) {
        this.bodyLimit = limit;
    }

    long bodyLimit() {
        return bodyLimit;
    }

    /**
     * Counts {@code n} received body bytes (DATA payload, padding excluded); {@code true} once the body
     * went past its limit. Connection thread only.
     */
    boolean exceedsBodyLimit(int n) {
        bodyBytesReceived += n;
        return bodyBytesReceived > bodyLimit;
    }

    /**
     * Records that the body went past its limit. {@code true} when the response has already started:
     * the caller resets the stream with CANCEL. Otherwise the body stays buffered until the reader, the
     * response or a gRPC route decides: a reader fails, a response becomes a 413, a gRPC call reads on.
     * Connection thread only.
     */
    boolean passBodyLimit() {
        bodyPhase.compareAndSet(RESPONSE_PENDING, BODY_OVER_LIMIT);
        return bodyPhase.get() == RESPONSE_STARTED;
    }

    /**
     * Claims the response for the dispatch. {@code false} when the request body went past its limit
     * first: the dispatch then answers 413 instead of the handler's response.
     */
    boolean startResponse() {
        return bodyPhase.compareAndSet(RESPONSE_PENDING, RESPONSE_STARTED) || !rejectBody();
    }

    /**
     * Turns a body over its limit into a rejected one: the buffered DATA is dropped and every read
     * fails from then on. {@code true} when the body is rejected, {@code false} when it is within its
     * limit, exempt, or its response already started. The queue is cleared under the lock {@link
     * #offerData} takes, after the phase changed: a frame the connection thread offers once its limit
     * check passed is dropped, never queued behind the cleared queue (BUG-20261210-94).
     */
    boolean rejectBody() {
        if (bodyPhase.compareAndSet(BODY_OVER_LIMIT, BODY_TOO_LARGE)) {
            queueLock.lock();
            try {
                dataQueue.clear();
                tail = null;
                buffersTaken = buffersQueued;
            } finally {
                queueLock.unlock();
            }
            releaseUnreadBytes(); // outside the lock: giving the room back writes a frame
            dataQueue.add(ByteBuffer.allocate(0)); // wakes a reader waiting on another thread
        }
        return bodyPhase.get() == BODY_TOO_LARGE;
    }

    /** Whether the body was rejected for going past its limit: its DATA is dropped and not credited. */
    boolean bodyTooLarge() {
        return bodyPhase.get() == BODY_TOO_LARGE;
    }

    /**
     * Exempts the stream from the body limit: the router sent it to a gRPC handler, whose call carries
     * a sequence of messages rather than one body (ruling P-1). Decided by the route, never by a client
     * header. A body already over the limit but not yet rejected is read on.
     */
    void exemptFromBodyLimit() {
        if (!bodyPhase.compareAndSet(RESPONSE_PENDING, BODY_LIMIT_EXEMPT)) {
            bodyPhase.compareAndSet(BODY_OVER_LIMIT, BODY_LIMIT_EXEMPT);
        }
    }

    /** The one reader of the request body, created by the first {@link #createBody()}. */
    private final AtomicReference<Http2BodyInputStream> bodyInput = new AtomicReference<>();

    /**
     * Creates a Body fed by the data queue. Every body of the stream reads through one stream: {@code request.body()}
     * and the gRPC call the router hands the stream to read on from each other, and the bytes one of them buffered are
     * never lost to the other (BUG-20261210-93).
     */
    public Body createBody() {
        Http2BodyInputStream input = bodyInput.get();
        if (input == null) {
            Http2BodyInputStream created = new Http2BodyInputStream(this);
            Http2BodyInputStream first = bodyInput.compareAndExchange(null, created);
            input = first != null ? first : created;
        }
        return Body.of(input);
    }

    // --- The failed read of the request body (BUG-20261210-47) ---

    /** The first {@link IOException} a read of the request body threw; set by the reading thread. */
    private final AtomicReference<IOException> bodyReadFailure = new AtomicReference<>();

    /** Records {@code failure} unless a read of the body failed before. */
    void bodyReadFailed(IOException failure) {
        bodyReadFailure.compareAndSet(null, failure);
    }

    /**
     * The first {@link IOException} a read of the request body threw, {@code null} when none failed: the connection
     * tells it, escaping the handler, from a failure of the application.
     */
    IOException bodyReadFailure() {
        return bodyReadFailure.get();
    }
}
