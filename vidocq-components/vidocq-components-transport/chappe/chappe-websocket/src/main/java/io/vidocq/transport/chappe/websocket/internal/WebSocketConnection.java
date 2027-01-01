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
package io.vidocq.transport.chappe.websocket.internal;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.internal.HandlerFailureLog;
import io.vidocq.transport.chappe.http.internal.PeerBudget;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

/**
 * Active WebSocket connection — implements {@link WebSocket} and the I/O loop, the same on both sides but for the
 * masking of the frames ({@link WebSocketRole}).
 * <p>
 * Executed, on a server, on the virtual thread initially allocated to the HTTP connection by {@code chappe-core}, and on
 * a client, on the one {@code WebSocketClient} starts for it.
 * Writes are serialized via {@link #writeLock}: multiple threads (for example an application timer
 * calling {@code sendText}) can write without risking frame interleaving (RFC 6455 §5.4).
 * All incoming frames are dispatched to the {@link WebSocketHandler} on that same thread —
 * no synchronization is required for handler-side reads.
 */
public final class WebSocketConnection implements WebSocket {

    private static final System.Logger LOG = System.getLogger(WebSocketConnection.class.getName());

    /**
     * Longest idle timeout applied, about 73 years: a larger one (up to {@code ChronoUnit.FOREVER}) is saturated to
     * it, so the arithmetic in nanoseconds cannot overflow.
     */
    private static final Duration MAX_IDLE_TIMEOUT = Duration.ofNanos(Long.MAX_VALUE / 4);

    /**
     * The payload of the keep-alive Ping: the Pong that echoes it answers Chappe, not the application, and does not
     * reach {@link WebSocketHandler#onPong}.
     */
    private static final byte[] IDLE_PING_PAYLOAD = "chappe-idle-ping".getBytes(StandardCharsets.US_ASCII);

    /** The pings a peer may send at once, each answered with a Pong (BUG-20261210-73). */
    static final int PING_BURST = 1_000;

    /** The pace at which the peer's allowance of pings comes back, up to {@link #PING_BURST}. */
    static final int PINGS_PER_SECOND = 100;

    /** Where the peer's frames are read from: between two frames, and inside one. */
    private final WebSocketFrameReader.FrameChannels frameChannels;

    private final WritableByteChannel writeChannel;
    private final Closeable closeable;
    private final Closeable abortCloseable;
    private final ByteBuffer readBuffer;
    private final WebSocketHandler handler;
    private final Request handshake;
    private final String subprotocol;
    private final WebSocketRole role;
    /** The connection as the log names it: the path on a server; on a client the origin alone, see the constructor. */
    private final String logTarget;

    private final boolean secure;
    private final InetSocketAddress remoteAddress;

    private final ReentrantLock writeLock = new ReentrantLock();
    private final Map<String, Object> attributes = new LinkedHashMap<>();

    private final Runnable onCloseSent;

    /** {@link #messageDeadlineNanos}'s span in nanoseconds, {@code 0} for no bound. */
    private final long messageTimeoutNanos;

    private volatile boolean open = true;
    private volatile boolean closeSent;
    private volatile boolean closeReceived;
    private volatile boolean aborted;
    /** {@link #maxMessageSize()}: set by any thread, read by the reading thread at each frame header. */
    private volatile int maxMessageSize = DEFAULT_MAX_MESSAGE_SIZE;

    /** {@link #idleTimeout()} in nanoseconds, {@code 0} for no bound: set by any thread, read by the idle keeper. */
    private volatile long idleTimeoutNanos = nanos(DEFAULT_IDLE_TIMEOUT);

    /**
     * {@link System#nanoTime()} of the last activity of the session: a byte read from the peer, a frame the
     * application sent, the end of a handler call, or the start of the session.
     */
    private volatile long lastActivityNanos;

    /**
     * Set while a handler runs on the reading thread: nothing is read meanwhile, and that time is the application's,
     * not idle time.
     */
    private volatile boolean dispatching;

    /** What {@link #idleWait} returns once the session ended for being idle. */
    private static final long SESSION_CLOSED = -1L;

    /** Whether the keeper sent its Ping for the silence that started at {@link #pingedFor}: the keeper's thread only. */
    private boolean pinged;

    private long pingedFor;

    /** Set once {@link #run} is over: the idle keeper stops. */
    private volatile boolean ended;

    /** The thread that bounds the idle time of the session (BUG-20261210-1), once {@code onOpen} returned. */
    private final AtomicReference<Thread> idleKeeper = new AtomicReference<>();

    /**
     * The code and reason {@code onClose} reports: those of the peer's Close, or of the Close this side sent to refuse
     * what the peer sent (BUG-20261210-74).
     */
    private int receivedCloseCode = CloseCodes.NO_STATUS_RCVD;

    private String receivedCloseReason = "";

    /**
     * The pings the peer may still send: {@link #PING_BURST}, refilled at {@link #PINGS_PER_SECOND}, the token bucket
     * HTTP/2 keeps for its frames that serve no request (BUG-20261210-146). Reading thread only.
     */
    private final PeerBudget peerPings = new PeerBudget(PING_BURST, PINGS_PER_SECOND);

    /**
     * The longest wait for the peer's Close, after the one this side sent for a message that took too long: the
     * message timeout, but no more than this.
     */
    private static final long MAX_MESSAGE_CLOSE_WAIT_NANOS =
            Duration.ofSeconds(5).toNanos();

    /** The reason of the Close frame sent for a message that took too long. */
    static final String MESSAGE_TIMEOUT_REASON = "Message not completed in time";

    /**
     * When the message being assembled must be complete ({@link System#nanoTime()}, compared by difference), {@code
     * 0} while none is partly received. Written by the reading thread at the first fragment of a message and when it
     * is complete; read by the idle keeper, which ends the session once it passes.
     */
    private volatile long messageDeadlineNanos;

    /**
     * Whether {@link #messageDeadlineNanos} was armed for the data frame being read, at its header, with no message
     * partly received: read by the reading thread only.
     */
    private boolean frameClock;

    /**
     * The deadline the last frame read was bounded by from its header, {@code 0} for none: a message it starts keeps
     * it. Read by the reading thread only.
     */
    private long firstFrameDeadlineNanos;

    /** Set by the idle keeper when it ended the session for a message that took too long. */
    private volatile boolean messageExpired;

    // Data message being assembled, read by the reading thread only.
    private int currentDataOpcode = -1;
    /** Not {@code null} exactly while a message is being assembled. */
    private MessageBuffer messageBuf;

    /** Whether the message being received goes to the handler in parts: {@link #messageBuf} is then {@code null}. */
    private boolean inParts;

    /** The decoder of a text received in parts, {@code null} otherwise. */
    private TextParts textParts;

    /** Under {@link #writeLock}. */
    private final OutgoingParts outgoing = new OutgoingParts();

    public WebSocketConnection(
            ReadableByteChannel readChannel,
            WritableByteChannel writeChannel,
            Closeable closeable,
            ByteBuffer readBuffer,
            WebSocketHandler handler,
            Request handshake,
            String subprotocol) {
        this(
                new WebSocketChannels(readChannel, writeChannel, closeable, readBuffer, closeable),
                handler,
                handshake,
                subprotocol,
                () -> {});
    }

    /**
     * @param channels the I/O the connection runs on
     * @param onCloseSent runs at most once, after a {@code close()} or {@code sendClose()} call that sent the Close
     *     frame, on that call's thread; a Close the connection sends itself (the echo of the peer's Close, a
     *     protocol error) does not run it. The caller bounds the wait for the peer's Close with it (CHAPPE-056)
     */
    public WebSocketConnection(
            WebSocketChannels channels,
            WebSocketHandler handler,
            Request handshake,
            String subprotocol,
            Runnable onCloseSent) {
        this(channels, channels.readChannel(), handler, handshake, subprotocol, onCloseSent);
    }

    /**
     * @param channels the I/O the connection runs on; the wait for the first byte of a message reads its {@code
     *     readChannel}, bounded by {@link #idleTimeout()} alone: a session may stay idle between two messages for
     *     that long, its peer pinged half way (BUG-20261210-1)
     * @param inFrameChannel what the rest of a frame is read from, once its first byte arrived: {@code
     *     readChannel} bounded by the server's {@code readTimeout}, so a peer that stops in the middle of a frame does
     *     not hold the connection (BUG-20261203-20). It also serves every frame while a message is partly received,
     *     unless the message has a timeout
     * @param onCloseSent see {@link #WebSocketConnection(WebSocketChannels, WebSocketHandler, Request, String,
     *     Runnable)}
     */
    public WebSocketConnection(
            WebSocketChannels channels,
            ReadableByteChannel inFrameChannel,
            WebSocketHandler handler,
            Request handshake,
            String subprotocol,
            Runnable onCloseSent) {
        this(channels, inFrameChannel, Duration.ZERO, handler, handshake, subprotocol, onCloseSent);
    }

    /**
     * @param messageTimeout how long a message may take, from its first fragment to its last: past it, the session
     *     ends with a Close frame of 1008, whatever the peer sent meanwhile; zero or negative for no bound
     * @see #WebSocketConnection(WebSocketChannels, ReadableByteChannel, WebSocketHandler, Request, String, Runnable)
     */
    public WebSocketConnection(
            WebSocketChannels channels,
            ReadableByteChannel inFrameChannel,
            Duration messageTimeout,
            WebSocketHandler handler,
            Request handshake,
            String subprotocol,
            Runnable onCloseSent) {
        this.messageTimeoutNanos = nanos(messageTimeout);
        this.onCloseSent = onCloseSent;
        var idle = new ActivityChannel(channels.readChannel());
        var inFrame = new ActivityChannel(inFrameChannel);
        // With a message timeout, the payload of a data frame is bounded as a whole by the message deadline, which
        // ends the session with a Close frame: a bound on each of its reads would race it, and cut the connection.
        this.frameChannels =
                new WebSocketFrameReader.FrameChannels(idle, inFrame, messageTimeoutNanos > 0L ? idle : inFrame);
        this.writeChannel = channels.writeChannel();
        this.closeable = channels.closeable();
        this.abortCloseable = channels.abortCloseable();
        this.readBuffer = channels.readBuffer();
        this.handler = handler;
        this.handshake = handshake;
        this.subprotocol = subprotocol;
        this.role = channels.role();
        // The URI a client connects to often carries a token, in its path or its query: the log names neither.
        this.logTarget =
                role == WebSocketRole.CLIENT ? ClientOrigin.of(handshake.uri()).toString() : handshake.path();
        this.secure = handshake.isSecure();
        this.remoteAddress = handshake.remoteAddress();
    }

    /**
     * Read loop — blocks until closure (Close handshake or EOF).
     * Called by {@code HttpConnection} after {@link WebSocketHandshake#writeResponse}.
     */
    public void run() {
        try {
            handler.onOpen(this, handshake);
        } catch (Exception e) {
            safeError(e);
            forceClose(CloseCodes.INTERNAL_ERROR, "onOpen failed");
            return;
        }

        try {
            startIdleKeeper();
            readLoop();
        } catch (WebSocketProtocolException pe) {
            safeError(pe);
            refuse(pe.closeCode(), pe.getMessage());
        } catch (IOException ioe) {
            // The read an abort cut is the abort itself, not an error of the session (CHAPPE-060).
            if (messageExpired) reportExpiredMessage();
            else {
                if (!aborted) safeError(ioe);
                receivedCloseCode = CloseCodes.ABNORMAL_CLOSURE;
            }
        } catch (Exception | LinkageError | AssertionError | StackOverflowError t) {
            // The boundary of the application's handler: besides an exception, a class that does not link, a failed
            // assertion or a recursion too deep still close the WebSocket with 1011 (RFC 6455 §7.4.1) and reach
            // onError. An error of the virtual machine itself, such as running out of memory, goes on: the finally
            // block closes the session, as for HttpConnection.
            safeError(t);
            refuse(CloseCodes.INTERNAL_ERROR, "handler error");
        } finally {
            // An abort ends the session abnormally, unless the peer's Close frame had already arrived; the
            // loop may also have stopped on the abort without a read failing (a handler call that returned).
            if (aborted && !closeReceived && !messageExpired) receivedCloseCode = CloseCodes.ABNORMAL_CLOSURE;
            stopIdleKeeper();
            notifyClose();
            forceClose();
        }
    }

    /**
     * Ends the session with a Close frame of this side, for what the peer sent or the handler did. {@code onClose} then
     * reports that code and reason: the session ended on this side's refusal, which reporting 1005 hid
     * (BUG-20261210-74). A Close that cannot be written reports 1006; one that was not sent, because a Close went out
     * before it or the connection was aborted, leaves the code as it is.
     */
    private void refuse(int code, String reason) {
        try {
            if (sendCloseFrame(code, reason, false)) {
                receivedCloseCode = code;
                receivedCloseReason = reason;
            }
        } catch (IOException _) {
            receivedCloseCode = CloseCodes.ABNORMAL_CLOSURE;
        }
    }

    // -- Idle bound (BUG-20261210-1) --

    /**
     * Starts the thread that bounds the idle time of the session, once {@code onOpen} returned. The thread is published
     * before it starts: published after, a timeout set in between found no thread to wake, and a keeper parked on a
     * zero timeout never saw the new one (BUG-20261210-1, a flake of {@code WebSocketIdleTimeoutTest}).
     */
    private void startIdleKeeper() {
        lastActivityNanos = System.nanoTime();
        Thread keeper = Thread.ofVirtual().name("chappe-ws-idle").unstarted(this::keepIdleBound);
        idleKeeper.set(keeper);
        keeper.start();
    }

    private void stopIdleKeeper() {
        ended = true;
        Thread keeper = idleKeeper.get();
        if (keeper != null) LockSupport.unpark(keeper);
    }

    /**
     * Pings the peer once half the idle timeout passed without activity, and ends the session once the whole timeout
     * passed: a Close frame with 1001, the wait for the peer's Close, then an abort if the session has not ended
     * within one more timeout. A handler that runs counts as activity for as long as it runs. A timeout set to zero
     * parks the keeper until another one is set.
     */
    private void keepIdleBound() {
        while (!ended) {
            long now = System.nanoTime();
            long messageLeft = messageTimeLeft(now);
            if (messageLeft <= 0L) {
                closeSlowMessage();
                return;
            }
            long wait = idleWait(now);
            if (wait == SESSION_CLOSED) return;
            wait = Math.min(wait, messageLeft);
            if (wait == Long.MAX_VALUE) LockSupport.park(this);
            else LockSupport.parkNanos(this, wait);
        }
    }

    /**
     * What the idle bound asks of the keeper at {@code now}: the nanoseconds to wait before it looks again, {@link
     * Long#MAX_VALUE} when the session has no idle timeout, or {@link #SESSION_CLOSED} once it ended the session for
     * being idle. The Ping goes out once for each stretch of silence, once half the timeout passed.
     */
    private long idleWait(long now) {
        long timeout = idleTimeoutNanos;
        if (timeout <= 0L) return Long.MAX_VALUE;
        long activity = dispatching ? now : lastActivityNanos;
        long idle = now - activity;
        if (idle >= timeout) {
            closeIdle(timeout);
            return SESSION_CLOSED;
        }
        long half = timeout - timeout / 2;
        if (idle < half) return half - idle;
        if (!pinged || pingedFor != activity) {
            pinged = true;
            pingedFor = activity;
            pingIdlePeer();
        }
        return timeout - idle;
    }

    /** Nanoseconds left to the message partly received, {@link Long#MAX_VALUE} when there is none. */
    private long messageTimeLeft(long now) {
        long deadline = messageDeadlineNanos;
        return deadline == 0L ? Long.MAX_VALUE : deadline - now;
    }

    /**
     * Ends the session of a peer whose message did not end in time: a Close frame with 1008, then an abort if the
     * session has not ended within the message timeout (at most {@link #MAX_MESSAGE_CLOSE_WAIT_NANOS}). The reading
     * thread drops what the message assembled as soon as it reads another frame, or at the abort.
     */
    private void closeSlowMessage() {
        LOG.log(System.Logger.Level.DEBUG, "WebSocket message not completed within its timeout, closing the session");
        try {
            sendCloseFrame(CloseCodes.POLICY_VIOLATION, MESSAGE_TIMEOUT_REASON, false);
        } catch (IOException _) {
            // the Close frame could not be written: the abort below ends the session
        } finally {
            // Set once the Close frame went out: the reading thread ends the session as soon as it sees it, and
            // would close the connection before the frame was written.
            messageExpired = true;
        }
        long wait = Math.min(messageTimeoutNanos, MAX_MESSAGE_CLOSE_WAIT_NANOS);
        long deadline = System.nanoTime() + wait;
        long left = wait;
        while (!ended && left > 0L) {
            LockSupport.parkNanos(this, left);
            left = deadline - System.nanoTime();
        }
        if (!ended) abort();
    }

    /** What {@code onClose} reports for a session ended because a message took too long: the Close this side sent. */
    private void reportExpiredMessage() {
        receivedCloseCode = CloseCodes.POLICY_VIOLATION;
        receivedCloseReason = MESSAGE_TIMEOUT_REASON;
    }

    /**
     * The keep-alive Ping, with {@link #IDLE_PING_PAYLOAD}; it is not activity of the session. A failed write ends the
     * read loop on its own.
     */
    private void pingIdlePeer() {
        try {
            sendFrame(WebSocketFrame.OP_PING, ByteBuffer.wrap(IDLE_PING_PAYLOAD));
        } catch (IOException _) {
            // the connection is closing or broken: the read loop reports it
        }
    }

    /** Closes a session idle for {@code timeout}: 1001, then an abort if it has not ended one timeout later. */
    private void closeIdle(long timeout) {
        LOG.log(System.Logger.Level.DEBUG, "WebSocket session idle past its timeout, closing it");
        try {
            sendClose(CloseCodes.GOING_AWAY, "idle timeout");
        } catch (IOException _) {
            // the Close frame could not be written: the abort below ends the session
        }
        long deadline = System.nanoTime() + timeout;
        long left = timeout;
        while (!ended && left > 0L) {
            LockSupport.parkNanos(this, left);
            left = deadline - System.nanoTime();
        }
        if (!ended) abort();
    }

    @Override
    public Duration idleTimeout() {
        long timeout = idleTimeoutNanos;
        return timeout <= 0L ? Duration.ZERO : Duration.ofNanos(timeout);
    }

    @Override
    public void idleTimeout(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        idleTimeoutNanos = nanos(timeout);
        Thread keeper = idleKeeper.get();
        if (keeper != null) LockSupport.unpark(keeper);
    }

    /** A timeout in nanoseconds, {@code 0} when zero or negative, saturated to {@link #MAX_IDLE_TIMEOUT}. */
    private static long nanos(Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) return 0L;
        return timeout.compareTo(MAX_IDLE_TIMEOUT) >= 0 ? MAX_IDLE_TIMEOUT.toNanos() : timeout.toNanos();
    }

    /** A read channel that records when the peer last sent a byte. */
    private final class ActivityChannel implements ReadableByteChannel {
        private final ReadableByteChannel delegate;

        ActivityChannel(ReadableByteChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            int n = delegate.read(dst);
            if (n > 0) lastActivityNanos = System.nanoTime();
            return n;
        }

        @Override
        public boolean isOpen() {
            return delegate.isOpen();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    /** Reads and handles frames until the close handshake, or the peer's EOF without a Close frame. */
    private void readLoop() throws Exception {
        boolean connected = true;
        while (connected && open && !closeReceived) {
            WebSocketFrame frame = readFrameOrNull();
            if (messageExpired) {
                // the keeper sent the Close frame: what the peer sent since does not matter
                reportExpiredMessage();
                connected = false;
            } else if (frame == null) {
                // Peer closed TCP without Close frame — abnormal closure.
                receivedCloseCode = CloseCodes.ABNORMAL_CLOSURE;
                connected = false;
            } else {
                dispatch(frame);
            }
        }
    }

    /**
     * Handles a frame, which may call the application's handler on this thread: the time it runs is not idle time,
     * and its end is activity (BUG-20261210-1).
     */
    private void dispatch(WebSocketFrame frame) throws Exception {
        dispatching = true;
        try {
            if (frame.isControl()) {
                handleControl(frame);
            } else {
                handleData(frame);
            }
        } finally {
            lastActivityNanos = System.nanoTime();
            dispatching = false;
        }
    }

    /**
     * The next frame, {@code null} when the peer closed TCP without a Close frame. Between two messages, the wait for
     * it is bounded by the idle timeout alone, which the idle keeper enforces (BUG-20261210-1). While a message is
     * partly received, what it assembled is held: the keeper bounds the message as a whole, from its first fragment
     * (see {@link #messageDeadlineNanos}), where a bound on each wait lets a peer that sends a Pong, or an empty
     * fragment, just under it, hold the message for ever. Without a message timeout, the wait for its next fragment is
     * bounded like the rest of a frame (BUG-20261203-20). The limit is read once the frame's header arrived: a limit
     * raised while the session waited applies to that frame.
     *
     * <p>A data frame that starts a message is bounded from its header: its payload, read a byte at a time if the peer
     * sends it so, is bounded as a whole by the message deadline, and not each of its reads alone. Once it is read,
     * that deadline stays the message's if the frame starts a message to assemble, and ends otherwise.
     */
    private WebSocketFrame readFrameOrNull() throws IOException {
        firstFrameDeadlineNanos = 0L;
        var budget = new WebSocketFrameReader.MessageBudget(
                this::maxMessageSize, messageBuf == null ? 0 : messageBuf.size(), this::startFrameClock);
        try {
            return WebSocketFrameReader.readFrame(readBuffer, channelsForNextFrame(), budget, role);
        } catch (EOFException _) {
            return null;
        } finally {
            if (frameClock) {
                frameClock = false;
                firstFrameDeadlineNanos = messageDeadlineNanos;
                messageDeadlineNanos = 0L;
            }
        }
    }

    /** The channels the next frame is read from: the wait for its first byte is bounded by the message deadline. */
    private WebSocketFrameReader.FrameChannels channelsForNextFrame() {
        if (messageBuf == null || messageTimeoutNanos > 0L) return frameChannels;
        return new WebSocketFrameReader.FrameChannels(frameChannels.inFrame(), frameChannels.inFrame());
    }

    /**
     * The header of a data frame arrived: when no message is partly received, its deadline starts now, while the
     * payload is read.
     */
    private void startFrameClock() {
        if (messageTimeoutNanos <= 0L || messageDeadlineNanos != 0L) return;
        frameClock = true;
        armMessageDeadline(System.nanoTime() + messageTimeoutNanos);
    }

    /**
     * The deadline of the message whose first fragment just arrived, counted from that fragment's header: the keeper
     * is woken to wait for it.
     */
    private void startMessageClock() {
        if (messageTimeoutNanos <= 0L) return;
        long first = firstFrameDeadlineNanos;
        armMessageDeadline(first != 0L ? first : System.nanoTime() + messageTimeoutNanos);
    }

    private void armMessageDeadline(long deadline) {
        messageDeadlineNanos = deadline == 0L ? 1L : deadline;
        Thread keeper = idleKeeper.get();
        if (keeper != null) LockSupport.unpark(keeper);
    }

    // -- Data frames (TEXT / BINARY / CONTINUATION) --
    // The reader refused a frame that would take its message past maxMessageSize, from its header.
    private void handleData(WebSocketFrame frame) throws Exception {
        checkSequence(frame.opcode());
        ByteBuffer payload = frame.payload();
        if (inParts) {
            dispatchPart(payload, frame.fin());
            return;
        }
        if (messageBuf == null) {
            if (frame.fin()) {
                // A message of one frame: dispatched from the frame's own array, without a copy.
                dispatchMessage(frame.opcode(), payload);
                return;
            }
            boolean text = frame.opcode() == WebSocketFrame.OP_TEXT;
            if (handler.takesParts(this, text)) {
                inParts = true;
                textParts = text ? new TextParts() : null;
                dispatchPart(payload, false);
                return;
            }
            currentDataOpcode = frame.opcode();
            messageBuf = new MessageBuffer(payload.remaining());
            startMessageClock();
        }
        messageBuf.write(
                payload.array(), payload.arrayOffset() + payload.position(), payload.remaining(), maxMessageSize);

        if (frame.fin()) {
            var full = messageBuf.toByteBuffer();
            int op = currentDataOpcode;
            currentDataOpcode = -1;
            messageBuf = null;
            messageDeadlineNanos = 0L;
            dispatchMessage(op, full);
        }
    }

    /** A continuation continues a message, a text or binary frame starts one (RFC 6455 §5.4). */
    private void checkSequence(int opcode) throws WebSocketProtocolException {
        boolean continuation = opcode == WebSocketFrame.OP_CONTINUATION;
        boolean started = inParts || messageBuf != null;
        if (continuation && !started) {
            throw new WebSocketProtocolException(CloseCodes.PROTOCOL_ERROR, "CONTINUATION without prior data frame");
        }
        if (!continuation && started) {
            throw new WebSocketProtocolException(
                    CloseCodes.PROTOCOL_ERROR, "New data frame while previous message incomplete");
        }
    }

    /** Reports the end of the session to the handler; a failure of its {@code onClose} goes to {@code onError}. */
    private void notifyClose() {
        try {
            handler.onClose(this, receivedCloseCode, receivedCloseReason);
        } catch (Exception e) {
            safeError(e);
        }
    }

    // -- Dispatch a full data frame --
    private void dispatchMessage(int opcode, ByteBuffer payload) throws Exception {
        if (opcode == WebSocketFrame.OP_TEXT) {
            String text;
            try {
                var decoder = StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
                text = decoder.decode(payload).toString();
            } catch (CharacterCodingException _) {
                throw invalidText();
            }
            handler.onText(this, text);
        } else {
            handler.onBinary(this, payload);
        }
    }

    /**
     * Hands a part to the handler. Nothing of the message is held, but the bytes of a character it starts: a part that
     * completes none is not worth a call, unless it ends the message.
     */
    private void dispatchPart(ByteBuffer payload, boolean last) throws Exception {
        TextParts text = textParts;
        if (last) {
            inParts = false;
            textParts = null;
        }
        if (text == null) {
            handler.onBinaryPart(this, payload, last);
            return;
        }
        String part;
        try {
            part = text.decode(payload, last);
        } catch (CharacterCodingException _) {
            throw invalidText();
        }
        if (last || !part.isEmpty()) handler.onTextPart(this, part, last);
    }

    private static WebSocketProtocolException invalidText() {
        return new WebSocketProtocolException(CloseCodes.INVALID_PAYLOAD_DATA, "Invalid UTF-8 in TEXT frame");
    }

    // -- Control frames --
    private void handleControl(WebSocketFrame frame) throws Exception {
        switch (frame.opcode()) {
            case WebSocketFrame.OP_PING -> {
                takePing();
                // RFC §5.5.2: reply with PONG using exactly the same payload, also once this side's Close went out:
                // the RFC asks for one until the peer's Close is received, and that Close ends this loop.
                var pongPayload = frame.payload().duplicate();
                writeLocked(() -> writeFrame(true, WebSocketFrame.OP_PONG, pongPayload));
                handler.onPing(this, frame.payload().duplicate());
            }
            case WebSocketFrame.OP_PONG -> handlePong(frame);
            case WebSocketFrame.OP_CLOSE -> handleClose(frame);
            default ->
                throw new WebSocketProtocolException(
                        CloseCodes.PROTOCOL_ERROR,
                        "Unexpected control opcode 0x" + Integer.toHexString(frame.opcode()));
        }
    }

    /**
     * Takes one Ping of the peer from its allowance: {@link #PING_BURST} at once, refilled at {@link #PINGS_PER_SECOND}.
     * Each Ping costs this side a Pong and a call of {@code onPing}, and the peer next to nothing: past its allowance,
     * the session ends with 1008, as an HTTP/2 connection ends with ENHANCE_YOUR_CALM (BUG-20261210-73).
     */
    private void takePing() throws WebSocketProtocolException {
        if (!peerPings.take()) {
            throw new WebSocketProtocolException(CloseCodes.POLICY_VIOLATION, "Too many pings");
        }
    }

    /**
     * Hands a Pong to the application, unless it answers the keep-alive Ping: that one is Chappe's, and its arrival is
     * activity, already counted.
     */
    private void handlePong(WebSocketFrame frame) throws Exception {
        if (frame.payload().equals(ByteBuffer.wrap(IDLE_PING_PAYLOAD))) return;
        handler.onPong(this, frame.payload());
    }

    private void handleClose(WebSocketFrame frame) throws IOException {
        var p = frame.payload();
        int code = CloseCodes.NO_STATUS_RCVD;
        String reason = "";
        if (p.remaining() == 1) {
            throw new WebSocketProtocolException(CloseCodes.PROTOCOL_ERROR, "Close payload must be 0 or ≥ 2 bytes");
        }
        if (p.remaining() >= 2) {
            code = ((p.get() & 0xFF) << 8) | (p.get() & 0xFF);
            if (!CloseCodes.isValidOnWire(code)) {
                // §7.4.1: invalid received code -> PROTOCOL_ERROR
                throw new WebSocketProtocolException(CloseCodes.PROTOCOL_ERROR, "Invalid close code: " + code);
            }
            if (p.hasRemaining()) {
                var reasonBytes = new byte[p.remaining()];
                p.get(reasonBytes);
                try {
                    reason = StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(reasonBytes))
                            .toString();
                } catch (CharacterCodingException _) {
                    throw new WebSocketProtocolException(
                            CloseCodes.INVALID_PAYLOAD_DATA, "Invalid UTF-8 in Close reason");
                }
            }
        }
        receivedCloseCode = code;
        receivedCloseReason = reason;
        closeReceived = true;
        // Echo close if we did not already initiate it.
        if (!closeSent) {
            sendCloseSilent(code == CloseCodes.NO_STATUS_RCVD ? CloseCodes.NORMAL_CLOSURE : code, "");
        }
    }

    // -- WebSocket implementation --

    @Override
    public void sendText(String message) throws IOException {
        checkOpen();
        sendMessage(WebSocketFrame.OP_TEXT, StandardCharsets.UTF_8.encode(message));
    }

    @Override
    public void sendBinary(ByteBuffer payload) throws IOException {
        checkOpen();
        sendMessage(WebSocketFrame.OP_BINARY, payload);
    }

    /** Writes a message of one frame, which no message in parts may be waiting to end. */
    private void sendMessage(int opcode, ByteBuffer payload) throws IOException {
        writeData(() -> {
            outgoing.requireNone();
            writeFrame(true, opcode, payload);
        });
    }

    @Override
    public void sendTextPart(String part, boolean last) throws IOException {
        Objects.requireNonNull(part, "part");
        checkOpen();
        writeData(() -> {
            int opcode = outgoing.next(WebSocketFrame.OP_TEXT, last);
            writeFrame(last, opcode, outgoing.encode(part, last));
        });
    }

    @Override
    public void sendBinaryPart(ByteBuffer part, boolean last) throws IOException {
        Objects.requireNonNull(part, "part");
        checkOpen();
        writeData(() -> writeFrame(last, outgoing.next(WebSocketFrame.OP_BINARY, last), part));
    }

    /** Runs {@code write}, of a data frame of the application, as {@link #sendApplicationFrame} writes the others. */
    private void writeData(IoTask write) throws IOException {
        writeLocked(() -> {
            requireWritable();
            write.run();
        });
        lastActivityNanos = System.nanoTime();
    }

    /** No data frame follows the Close frame (RFC 6455 §5.5.1). */
    private void requireWritable() throws IOException {
        if (writesClosed()) throw new IOException("WebSocket closed");
    }

    /**
     * Writes a control frame of the application, unless the Close frame was sent, or the connection aborted, while this
     * call waited for {@code writeLock}: no data frame follows the Close frame (RFC 6455 §5.5.1), nor a ping or a
     * pong of the application. Once the Close frame went out, no write of the application holds {@code writeLock}
     * past this check; only the automatic Pong of a Ping the peer sent before its Close may (RFC 6455 §5.5.2).
     */
    private void sendFrame(int opcode, ByteBuffer payload) throws IOException {
        writeLocked(() -> {
            requireWritable();
            writeFrame(true, opcode, payload);
        });
    }

    /**
     * {@link #sendFrame} for a frame the application sends, which is activity of the session: a server that pushes to
     * its peer keeps the session (BUG-20261210-1). The keep-alive Ping is not.
     */
    private void sendApplicationFrame(int opcode, ByteBuffer payload) throws IOException {
        sendFrame(opcode, payload);
        lastActivityNanos = System.nanoTime();
    }

    /** Whether nothing more may be written: this side's Close frame went out, or the connection was aborted. */
    private boolean writesClosed() {
        return closeSent || aborted;
    }

    @Override
    public void sendPing(ByteBuffer payload) throws IOException {
        checkOpen();
        if (payload.remaining() > 125) {
            throw new IOException("PING payload must be ≤ 125 bytes");
        }
        sendApplicationFrame(WebSocketFrame.OP_PING, payload);
    }

    @Override
    public void sendPong(ByteBuffer payload) throws IOException {
        checkOpen();
        if (payload.remaining() > 125) {
            throw new IOException("PONG payload must be ≤ 125 bytes");
        }
        sendApplicationFrame(WebSocketFrame.OP_PONG, payload);
    }

    /** Sends the Close frame as {@link #sendClose(int, String)} does; whether it sent it does not matter here. */
    @Override
    public void close(int code, String reason) throws IOException {
        sendClose(code, reason);
    }

    /**
     * Does nothing once the connection was aborted, also when this call was queued on {@link #writeLock} at the
     * abort, or writing its Close frame when the abort cut that write (CHAPPE-060). Nor does it once the peer's
     * Close was read: the read thread echoes it, so the caller hears that the peer closed first.
     *
     * @return whether this call sent the Close frame
     */
    @Override
    public boolean sendClose(int code, String reason) throws IOException {
        boolean sent;
        try {
            sent = sendCloseFrame(code, reason, true);
        } catch (IOException e) {
            // The abort cut the Close frame's write: the connection is closed, which is what this call asked for.
            if (!aborted) throw e;
            return false;
        }
        if (sent) onCloseSent.run();
        return sent;
    }

    /**
     * Sends the Close frame unless one was sent already or the connection was aborted, and, for a close of the
     * application, unless the peer's Close was read: the read thread echoes that one. The check, the write and
     * {@code closeSent} are one step under {@code writeLock}, so two threads never send two frames.
     *
     * @param local a close of the application ({@link #sendClose(int, String)}), not one the connection sends itself
     * @return {@code true} when this call sent the frame
     */
    private boolean sendCloseFrame(int code, String reason, boolean local) throws IOException {
        if (closeTaken(local)) return false;
        var payload = buildClosePayload(code, reason);
        var sent = new boolean[1];
        writeLocked(() -> {
            if (closeTaken(local)) return;
            writeFrame(true, WebSocketFrame.OP_CLOSE, payload);
            closeSent = true;
            sent[0] = true;
        });
        return sent[0];
    }

    /**
     * Whether a close may no longer send its frame: one went out, the connection was aborted, or, for a close of
     * the application, the peer's Close arrived.
     */
    private boolean closeTaken(boolean local) {
        return writesClosed() || (local && closeReceived);
    }

    /**
     * Marks the connection closed and closes it with {@code abortCloseable}, without {@link #writeLock}, which a
     * send blocked on a peer that does not read holds: that send fails with an {@link IOException}, and so does
     * the read loop's read; {@link #run} then reports 1006 to {@code onClose}, once. A {@link #close} from then on
     * does nothing (CHAPPE-060).
     */
    @Override
    public void abort() {
        aborted = true;
        open = false;
        closeQuietly(abortCloseable);
    }

    @Override
    public boolean isOpen() {
        return open && !closeSent && !closeReceived;
    }

    @Override
    public InetSocketAddress remoteAddress() {
        return remoteAddress;
    }

    @Override
    public boolean isSecure() {
        return secure;
    }

    @Override
    public String subprotocol() {
        return subprotocol;
    }

    @Override
    public Object attribute(String key) {
        return attributes.get(key);
    }

    @Override
    public WebSocket attribute(String key, Object value) {
        if (value == null) attributes.remove(key);
        else attributes.put(key, value);
        return this;
    }

    @Override
    public int maxMessageSize() {
        return maxMessageSize;
    }

    @Override
    public void maxMessageSize(int bytes) {
        if (bytes < 0) throw new IllegalArgumentException("maxMessageSize must not be negative: " + bytes);
        maxMessageSize = Math.min(bytes, WebSocketFrameReader.MAX_PAYLOAD);
    }

    // -- Helpers --

    private void checkOpen() throws IOException {
        if (!open || closeSent) throw new IOException("WebSocket closed");
    }

    private static ByteBuffer buildClosePayload(int code, String reason) {
        byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
        if (reasonBytes.length > 123) {
            // Truncate: max 125 for frame payload, 2 bytes reserved for code.
            var truncated = new byte[123];
            System.arraycopy(reasonBytes, 0, truncated, 0, 123);
            reasonBytes = truncated;
        }
        var buf = ByteBuffer.allocate(2 + reasonBytes.length);
        buf.putShort((short) code);
        buf.put(reasonBytes);
        buf.flip();
        return buf;
    }

    private void sendCloseSilent(int code, String reason) {
        try {
            sendCloseFrame(code, reason, false);
        } catch (IOException _) {
            // Ignore — TCP is already broken.
        }
    }

    private void forceClose(int code, String reason) {
        sendCloseSilent(code, reason);
        forceClose();
    }

    private void forceClose() {
        open = false;
        closeQuietly(closeable);
    }

    private static void closeQuietly(Closeable connection) {
        try {
            connection.close();
        } catch (IOException _) {
            // Ignore: the connection is gone either way
        }
    }

    @FunctionalInterface
    private interface IoTask {
        void run() throws IOException;
    }

    /** Writes one whole frame, masked when this side is a client; under {@link #writeLock}. */
    private void writeFrame(boolean fin, int opcode, ByteBuffer payload) throws IOException {
        if (role == WebSocketRole.CLIENT) {
            WebSocketFrameWriter.writeMaskedFrame(writeChannel, fin, opcode, payload);
        } else {
            WebSocketFrameWriter.writeFrame(writeChannel, fin, opcode, payload);
        }
    }

    private void writeLocked(IoTask task) throws IOException {
        try {
            writeLock.lockInterruptibly();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while acquiring WebSocket write lock");
        }
        try {
            task.run();
        } finally {
            writeLock.unlock();
        }
    }

    private void safeError(Throwable t) {
        // Surface the failure through the framework log before delegating: a WebSocketHandler is not
        // required to override onError (its default is a no-op), so without this an exception thrown by
        // a handler callback would vanish without a trace. Routine network/protocol noise (peer dropped
        // the connection, client protocol violation) stays at DEBUG; an unexpected handler-side failure
        // is logged at WARNING so it is actually visible: one escaped line, rationed as the failures of
        // every handler, the stack trace at DEBUG (BUG-20261216-16).
        if (t instanceof IOException || t instanceof WebSocketProtocolException) {
            LOG.log(System.Logger.Level.DEBUG, "WebSocket connection closed on error", t);
        } else {
            HandlerFailureLog.log(LOG, "WebSocket handler", handshake.method(), logTarget, t, "reported to onError");
        }
        try {
            handler.onError(this, t);
        } catch (Exception | LinkageError | AssertionError | StackOverflowError _) {
            // Ignore: whatever the application raises in onError, the session still closes
        }
    }
}
