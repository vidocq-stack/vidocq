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

import io.vidocq.jakartaee.foy.spi.websocket.WebSocketListener;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketPeer;
import jakarta.servlet.http.HttpSession;
import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.DecodeException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Extension;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One WebSocket connection seen through the Jakarta API, and the listener of its transport events
 * (WEBSOCKET.md section 5.4). The handshake data is captured when the handshake runs; the transport
 * delivers one event at a time, so the endpoint and its message handlers never see two threads at
 * once.
 *
 * <p>Every frame in or out counts as activity for the idle timeout. Within the container's default idle timeout, a
 * session quiet for half of it is pinged, and closed at its end when the peer sent nothing since: a live peer answers
 * the ping and stays open, a silent one does not hold its connection for ever (BUG-20261210-11). The pong of that ping
 * reaches no pong handler; a timeout the application sets sends no ping. A message larger than the
 * session's maximum closes it with 1009, unread; a message handler that throws is reported to
 * {@code Endpoint.onError} and the session stays open; an {@code Endpoint.onOpen} that throws is
 * reported, then the session closes with 1011 (an {@code Error} is not reported: the session closes,
 * then it propagates). {@code Endpoint.onClose} runs once, with the reason of the side that closed first,
 * also when a Close of the peer or of the undeploy crosses this side's: this side's, unless the transport
 * answers that another Close came first ({@link WebSocketPeer#close(int, String)}) or reports a Close of the
 * peer before this side's close answered; then the session leaves the open sessions, its timer stops and its
 * queued asynchronous sends fail. No {@code Endpoint.onError} follows it.
 *
 * <p>A close the container initiates (the idle and send timeouts, a message too big, a failed
 * {@code onOpen}) sends its own code to the peer, but {@code Endpoint.onClose} hears 1006 with the same
 * reason (Jakarta WebSocket 2.2 section 2.1.5), so the endpoint tells it from a close of the peer. A close
 * the application initiates with {@link #close(CloseReason)} keeps the application's code: the spec's rule
 * names the container. The transport applies the same rule to the closes it initiates, the undeploy's
 * among them ({@link WebSocketListener#onClose(int, String)}).
 *
 * <p>A session whose handshake ran authenticated within an HTTP session follows that HTTP session (Jakarta WebSocket
 * 2.2 section 7.2, BUG-20261212-10): when it is invalidated or expires, {@link #getUserPrincipal()} answers
 * {@code null} and the container closes the session with 1008 ({@link #httpSessionEnded()}); so it does when that
 * HTTP session logs out without an invalidation ({@link #loggedOut()}, BUG-20261212-11).
 */
final class FoySession implements Session, WebSocketListener {

    private static final System.Logger LOG = System.getLogger(FoySession.class.getName());


    private static final String PROTOCOL_VERSION = "13";
    private static final int MAX_CONTROL_PAYLOAD = 125;
    /** The application data of the container's keep-alive pings, which their pongs carry back. */
    private static final byte[] KEEP_ALIVE = "io.vidocq.foy.keep-alive".getBytes(StandardCharsets.US_ASCII);
    /** The close of a failed {@code onOpen}, as the peer reads it. */
    private static final CloseReason ON_OPEN_FAILED =
            new CloseReason(CloseCodes.UNEXPECTED_CONDITION, "onOpen failed");
    /** The close of a session whose authenticating HTTP session ended, as the peer reads it. */
    private static final CloseReason HTTP_SESSION_ENDED =
            new CloseReason(CloseCodes.VIOLATED_POLICY, "the HTTP session ended");
    /** The close of a session whose authenticating HTTP session logged out, as the peer reads it. */
    private static final CloseReason LOGGED_OUT = new CloseReason(CloseCodes.VIOLATED_POLICY, "the user logged out");
    /**
     * How long {@link #onClose} waits at most for the answer of a close in flight. The transport gives that answer
     * once the close gets past the write in progress, if any; with chappe that write can be its automatic Pong of a
     * Ping the peer sent before its Close, stalled on a peer that does not read for up to the write timeout, which
     * this bound keeps {@code onClose}, and the undeploy that runs it, from waiting for.
     */
    static final Duration CLOSE_ANSWER_WAIT = Duration.ofMillis(250);

    /**
     * How long a close of this side waits for its Close frame to go out before it cuts the connection
     * ({@link WebSocketPeer#abort()}). The frame waits behind the write in progress, which a peer that reads at a
     * trickle can hold for as long as it keeps each slice of it within the transport's write timeout: without this
     * bound the idle timeout, the send timeout and {@code Session.close()} would end nothing meanwhile
     * (BUG-20261212-18). A close that goes out within it is an orderly close, unchanged.
     */
    static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

    /**
     * What the transport's idle bound adds to twice a timeout the application sets: its ping, at half that bound, then
     * comes 5 seconds after this session's timer expired, however short the timeout, even on a loaded machine
     * ({@link #transportIdleTimeout(long, long)}).
     */
    static final Duration TRANSPORT_IDLE_MARGIN = Duration.ofSeconds(10);

    private final FoyWebSocketContainer container;
    /** This connection's config: the registered one with this connection's own user properties. */
    private final SessionConfig config;
    private final Endpoint endpoint;
    private final String id;
    private final OpeningRequest request;
    /**
     * The id under which the container watches {@link OpeningRequest#login()}, {@code null} when it does not. It
     * may lag behind an id change that runs while this session closes: the container then keeps this closed session
     * under the new id until that HTTP session ends, when ending it again does nothing. Harmless, and bounded by the
     * life of the HTTP session.
     */
    private volatile String watchedUnder;
    /**
     * The HTTP session that authenticated this session ended or logged out: {@link #getUserPrincipal()} answers
     * {@code null}.
     */
    private final AtomicBoolean loginEnded = new AtomicBoolean();
    private final String subprotocol;
    private final Coders coders;
    private final Runnable destruction;
    private final MessageHandlers handlers;
    private final SessionTimer timer;
    private final SendTurn sendTurn = new SendTurn(this::takesMessages, SendTurn.MAX_WAIT,
            () -> closeByContainer(new CloseReason(CloseCodes.GOING_AWAY, "send timeout")));
    /** A message over the maximum closed the session. Read and written by the thread that reads the connection. */
    private boolean messageRefused;
    private final BasicRemote basicRemote;
    private final AsyncRemote asyncRemote;
    private final AtomicReference<WebSocketPeer> peer = new AtomicReference<>();
    /**
     * Guards the close of this side ({@link #closing}, {@link #localClose}, {@link #localCloseSent}) and the start of
     * {@link #onClose}, which waits on {@link #closeAnswered} for a close in flight. Never held across I/O.
     */
    private final ReentrantLock closeLock = new ReentrantLock();
    /** How long {@link #onClose} waits at most for the answer of a close in flight ({@link #CLOSE_ANSWER_WAIT}). */
    private final Duration closeAnswerWait;
    /** How long a close of this side waits for its Close frame before it cuts the connection ({@link #CLOSE_TIMEOUT}). */
    private volatile Duration closeTimeout = CLOSE_TIMEOUT;
    /** Signalled when the transport answered a close of this side. */
    private final Condition closeAnswered = closeLock.newCondition();
    /** A close of this side is in flight: the transport has not answered yet whether it sent its Close frame. */
    private boolean closing;
    /**
     * The reason {@code Endpoint.onClose} reports when this side closed first: the application's own, or 1006 for a
     * close the container initiated. Set when a close of this side starts, and dropped when the transport answers
     * that another Close came first, or when that close was interrupted before it wrote anything and so never
     * started, which leaves a later close free to send: a close in flight, or one whose write failed, keeps it
     * against a cut.
     */
    private CloseReason localClose;
    /** The transport answered that this side's Close frame went out: {@link #localClose} holds, whatever follows. */
    private boolean localCloseSent;
    /** The write of this side's Close frame failed: no other Close came first, the connection broke under it. */
    private boolean localCloseFailed;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** The context class loader of the transport's callbacks: the application's. */
    @SuppressWarnings("java:S3077") // only the reference is published, and a class loader is thread-safe
    private volatile ClassLoader applicationLoader;
    private volatile boolean open;
    private final CountDownLatch onOpenReturned = new CountDownLatch(1);
    private volatile long maxIdleTimeout;
    /** The idle timeout is the container's default: a quiet session is pinged before it expires. */
    private volatile boolean keepAlive;
    /** The application set the idle timeout: the transport's idle bound follows it (BUG-20261210-52). */
    private volatile boolean idleTimeoutSetByApplication;
    /** A keep-alive ping went out and the peer sent nothing since. */
    private volatile boolean pingUnanswered;
    private volatile int maxTextMessageBufferSize;
    private volatile int maxBinaryMessageBufferSize;
    /**
     * Orders the changes of the two message limits with what they give the transport: two setters on two threads
     * cannot leave it the bound one of them computed before the other changed its limit. It orders the idle timeout
     * the same way.
     */
    private final ReentrantLock limitLock = new ReentrantLock();

    /**
     * A session for the handshake of {@code request}, run while the handshake does.
     *
     * @param config   the connection's config, whose user properties {@code modifyHandshake} filled
     * @param accepted what the handshake decided
     */
    FoySession(FoyWebSocketContainer container, SessionConfig config, Accepted accepted,
               OpeningRequest request) {
        this(container, config, accepted, request, CLOSE_ANSWER_WAIT);
    }

    /**
     * A session whose {@link #onClose} waits at most {@code closeAnswerWait} for the answer of a close in flight.
     */
    FoySession(FoyWebSocketContainer container, SessionConfig config, Accepted accepted,
               OpeningRequest request, Duration closeAnswerWait) {
        this.closeAnswerWait = closeAnswerWait;
        this.container = container;
        this.config = config;
        this.endpoint = accepted.endpoint();
        this.coders = accepted.coders();
        this.destruction = accepted.destruction();
        this.handlers = new MessageHandlers(coders);
        this.id = container.nextSessionId();
        this.request = request;
        this.subprotocol = accepted.subprotocol();
        this.maxIdleTimeout = container.getDefaultMaxSessionIdleTimeout();
        this.keepAlive = container.keepsAlive() && maxIdleTimeout > 0;
        this.idleTimeoutSetByApplication = container.idleTimeoutSetByApplication();
        this.maxTextMessageBufferSize = container.getDefaultMaxTextMessageBufferSize();
        this.maxBinaryMessageBufferSize = container.getDefaultMaxBinaryMessageBufferSize();
        this.timer = new SessionTimer(this::idleTimedOut, task -> applicationThread("foy-websocket-timer-", task));
        this.basicRemote = new BasicRemote(this);
        this.asyncRemote = new AsyncRemote(this, container.getDefaultAsyncSendTimeout(), container.limits(),
                container.sendBudget());
    }

    /** Sets how long a close of this side waits for its Close frame before it cuts the connection: for the tests. */
    void closeTimeout(Duration timeout) {
        closeTimeout = timeout;
    }

    /** The config the application gave. */
    EndpointConfig config() {
        return config.registered();
    }

    /** What the sessions {@link #getOpenSessions()} lists have in common. */
    Object scope() {
        return config.scope();
    }

    // ---------------------------------------------------------------- transport events

    /**
     * Opens the session: the addresses join the user properties, then {@code Endpoint.onOpen} runs.
     * When it throws an exception, the endpoint hears it and the session closes with 1011. When it
     * throws an {@code Error} (a failed static initializer), the session closes with 1011 and
     * {@code onClose} runs, with 1006, before the {@code Error} propagates to the transport, which may end
     * the connection without another event: neither the session, its timer nor its sends outlive it. Either
     * way, when the transport's Close went out first (the undeploy's), the session sends none and the
     * transport's {@code onClose}, which the SPI delivers once, reports that close, the one the peer read.
     */
    @Override
    public void onOpen(WebSocketPeer opened) {
        try {
            open(opened);
        } finally {
            onOpenReturned.countDown();
        }
    }

    /** Waits until {@link #onOpen} returned, whatever it did. */
    void awaitOnOpen() throws InterruptedException {
        onOpenReturned.await();
    }

    private void open(WebSocketPeer opened) {
        applicationLoader = Thread.currentThread().getContextClassLoader();
        peer.set(opened);
        changeLimits(() -> { });
        changeIdleTimeout(() -> { });
        config.opened(opened.remoteAddress(),
                request.localAddress() != null ? request.localAddress() : opened.localAddress());
        open = true;
        container.opened(this);
        if (maxIdleTimeout > 0) {
            timer.idle(keepAlive ? Math.max(1, maxIdleTimeout / 2) : maxIdleTimeout);
        }
        boolean returned = false;
        try {
            container.inRequestContext(this::openEndpoint);
            returned = true;
        } finally {
            if (!returned) {
                closeByContainer(ON_OPEN_FAILED);
                // Only a close of this side is reported here: the transport reports its own.
                if (closedFirst()) {
                    onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), ON_OPEN_FAILED.getReasonPhrase());
                }
            }
        }
    }

    /**
     * Initializes the encoders and the decoders, then runs {@code Endpoint.onOpen}; an exception of either is
     * reported, then the session closes with 1011.
     */
    private void openEndpoint() {
        try {
            coders.init(config);
            endpoint.onOpen(this, config);
        } catch (RuntimeException e) {
            endpoint.onError(this, e);
            closeByContainer(ON_OPEN_FAILED);
            // The caller of connectToServer gets a closed session, before the closing handshake ends.
            open = false;
        }
    }

    @Override
    public void onText(String text) {
        heard();
        if (text.length() > maxTextMessageBufferSize) {
            tooManyCharacters(text);
            return;
        }
        deliverMessage(() -> handlers.text(text));
    }

    @Override
    public void onBinary(ByteBuffer data) {
        heard();
        if (data.remaining() > maxBinaryMessageBufferSize) {
            tooManyBytes(data);
            return;
        }
        deliverMessage(() -> handlers.binary(data));
    }

    @Override
    public boolean takesParts(boolean text) {
        return handlers.takesParts(text);
    }

    /** A part of a text message: what the session holds of the message, hence what its limit bounds. */
    @Override
    public void onTextPart(String part, boolean last) {
        heard();
        if (part.length() > maxTextMessageBufferSize) {
            tooManyCharacters(part);
            return;
        }
        deliverMessage(() -> handlers.textPart(part, last));
    }

    /** As {@link #onTextPart(String, boolean)}, for a binary message. */
    @Override
    public void onBinaryPart(ByteBuffer part, boolean last) {
        heard();
        if (part.remaining() > maxBinaryMessageBufferSize) {
            tooManyBytes(part);
            return;
        }
        deliverMessage(() -> handlers.binaryPart(part, last));
    }

    /** Nothing follows a message refused for its size: what the peer sent before it read the Close has a hole. */
    private void deliverMessage(Delivery delivery) {
        if (!messageRefused) {
            deliver(delivery);
        }
    }

    private void tooManyCharacters(String text) {
        closeForAMessageTooBig(new CloseReason(CloseCodes.TOO_BIG, "text message of " + text.length()
                + " characters, the maximum is " + maxTextMessageBufferSize));
    }

    private void tooManyBytes(ByteBuffer data) {
        closeForAMessageTooBig(new CloseReason(CloseCodes.TOO_BIG, "binary message of " + data.remaining()
                + " bytes, the maximum is " + maxBinaryMessageBufferSize));
    }

    /** Activity only: the transport answered the ping itself. */
    @Override
    public void onPing(ByteBuffer data) {
        heard();
    }

    /** Activity; the pong of a keep-alive ping of the container reaches no pong handler. */
    @Override
    public void onPong(ByteBuffer data) {
        heard();
        if (!ByteBuffer.wrap(KEEP_ALIVE).equals(data)) {
            deliver(() -> handlers.pong(data));
        }
    }

    /** A frame came in: the idle timeout counts from now, and the peer answered the keep-alive ping, if any. */
    private void heard() {
        timer.touch();
        pingUnanswered = false;
    }

    /**
     * Runs {@code Endpoint.onError}, unless {@code Endpoint.onClose} already ran: {@code onError} precedes
     * {@code onClose}, never follows it (WEBSOCKET.md section 5.4), so a transport that reports an error
     * after the session closed, an {@code Error} from {@code onOpen} for one, only has it logged.
     */
    @Override
    public void onError(Throwable error) {
        if (closed.get()) {
            LOG.log(System.Logger.Level.DEBUG, () -> "The WebSocket session " + id
                    + " is closed: its endpoint does not hear this error", error);
            return;
        }
        container.inRequestContext(() -> endpoint.onError(this, error));
    }

    /** Runs a callback of the application with a CDI request context of its own. */
    void inRequestContext(Runnable callback) {
        container.inRequestContext(callback);
    }

    /** The connection ended before it opened, unless {@link #onClose} ran: destroys the instances of the handshake. */
    void neverOpened() {
        if (closed.compareAndSet(false, true)) {
            destruction.run();
        }
    }

    /**
     * Runs {@code Endpoint.onClose} once, with the local reason when this side closed first (the application's,
     * or 1006 for a close of the container), else the transport's: the peer's code, or 1006 for a close the
     * transport initiated or a cut connection; then the session leaves the open sessions, its timer stops, its
     * queued sends fail, and its encoders, its decoders and its endpoint are destroyed, once the
     * {@code SendHandler} of the send in progress, if any, was called.
     *
     * <p>This side closed first when the transport answered that its Close frame went out ({@link #keepsLocalReason}).
     * A close of this side whose write failed closed first too, unless the transport reports a Close of the peer (a
     * code other than 1006). One the transport has not answered, still in flight on another thread, keeps its
     * reason only against a bare cut (1006 with no reason), as Jakarta WebSocket 2.2 section 2.1.5 keeps the reason
     * of the side that closed first when the peer then vanishes: a Close of the peer, or a close the transport names
     * (the undeploy's, whose Close went out first or which cut the connection), wins. Once the peer no longer reads
     * as open (a Close went out or came in, or the connection was cut), the close in flight writes nothing more and
     * answers once the write in progress, if any, ends, so this waits for that answer, at most
     * {@link #CLOSE_ANSWER_WAIT}; it waits as well, within the same bound, when the transport names the close it
     * reports (1006 with a reason), since the answer then decides. While the peer still reads as open and the
     * transport reports a bare cut, the close in flight may wait for a send the peer does not read: this does not
     * wait for it, and that close keeps its reason.
     */
    @Override
    public void onClose(int code, String reason) {
        CloseReason local;
        closeLock.lock();
        try {
            awaitCloseAnswer(code, reason);
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            local = keepsLocalReason(code, reason) ? localClose : null;
        } finally {
            closeLock.unlock();
        }
        sendTurn.end();
        CloseReason heard = local != null ? local : new CloseReason(closeCode(code), reason);
        try {
            container.inRequestContext(() -> closeEndpoint(heard));
        } finally {
            open = false;
        }
    }

    private void closeEndpoint(CloseReason reason) {
        try {
            tellTheEndpoint(reason);
        } finally {
            container.closed(this);
            timer.stop();
            try {
                coders.destroy();
            } finally {
                asyncRemote.sessionClosed(destruction);
            }
        }
    }

    /** An {@code onClose} that fails reaches {@code onError}, as an {@code onOpen} does. */
    private void tellTheEndpoint(CloseReason reason) {
        try {
            endpoint.onClose(this, reason);
        } catch (RuntimeException e) {
            endpoint.onError(this, e);
        }
    }

    // ---------------------------------------------------------------- Session

    @Override
    public WebSocketContainer getContainer() {
        return container;
    }

    /**
     * Registers a handler whose class file tells its message type.
     *
     * @throws IllegalStateException when the type cannot be told (a lambda), a handler of the same
     *                               native type is registered, or no decoder gives the type
     */
    @Override
    public void addMessageHandler(MessageHandler handler) {
        handlers.add(handler);
    }

    /**
     * Registers a whole-message handler.
     *
     * @throws IllegalStateException when a handler of the same native type is registered, or no
     *                               decoder gives the type
     */
    @Override
    public <T> void addMessageHandler(Class<T> type, MessageHandler.Whole<T> handler) {
        handlers.add(type, handler);
    }

    /**
     * Registers a partial-message handler, which receives a fragmented message frame by frame, and any other as its
     * last part. The session holds none of the parts: its maximum bounds each of them, not the message.
     *
     * @throws IllegalStateException when a handler of the same native type is registered, or the type
     *                               is not {@code String}, {@code ByteBuffer} or {@code byte[]}
     */
    @Override
    public <T> void addMessageHandler(Class<T> type, MessageHandler.Partial<T> handler) {
        handlers.add(type, handler);
    }

    @Override
    public Set<MessageHandler> getMessageHandlers() {
        return handlers.all();
    }

    @Override
    public void removeMessageHandler(MessageHandler handler) {
        handlers.remove(handler);
    }

    @Override
    public String getProtocolVersion() {
        return PROTOCOL_VERSION;
    }

    @Override
    public String getNegotiatedSubprotocol() {
        return subprotocol;
    }

    @Override
    public List<Extension> getNegotiatedExtensions() {
        return List.of();
    }

    @Override
    public boolean isSecure() {
        return "wss".equals(request.uri().getScheme());
    }

    /**
     * Until {@code Endpoint.onClose} returns, the closing handshake included: it runs "immediately prior" to the close.
     * A send may fail before, since nothing goes out after a Close frame.
     */
    @Override
    public boolean isOpen() {
        return open;
    }

    /** Whether a message may still go out: no Close frame went out or came in, and the connection was not cut. */
    boolean takesMessages() {
        WebSocketPeer current = peer.get();
        return open && current != null && current.isOpen();
    }

    @Override
    public long getMaxIdleTimeout() {
        return maxIdleTimeout;
    }

    /**
     * No frame in or out for {@code milliseconds} closes the session with 1001, which {@code Endpoint.onClose}
     * hears as 1006, {@code "idle timeout"}; {@code 0} or less for none. The container sends no keep-alive ping
     * within a timeout the application sets. The transport's own idle bound follows it, none included, so that it
     * neither ends the session first nor outlives the application's choice (BUG-20261210-52,
     * {@link #transportIdleTimeout(long, long)}).
     */
    @Override
    public void setMaxIdleTimeout(long milliseconds) {
        changeIdleTimeout(() -> {
            keepAlive = false;
            idleTimeoutSetByApplication = true;
            maxIdleTimeout = milliseconds;
        });
        if (open) {
            timer.idle(milliseconds);
        }
    }

    /**
     * Runs {@code change} on the idle timeout, then gives the transport, once it is set, the idle bound of a timeout
     * the application set ({@link #transportIdleTimeout(long, long)}), for a session quiet since the last frame. The
     * container's own default leaves the transport its bound, within which the transport's pings keep a live peer open.
     * Under {@link #limitLock}: the timeout set last is the one the transport keeps.
     */
    private void changeIdleTimeout(Runnable change) {
        limitLock.lock();
        try {
            change.run();
            WebSocketPeer transport = peer.get();
            if (transport != null && idleTimeoutSetByApplication) {
                transport.idleTimeout(transportIdleTimeout(maxIdleTimeout, timer.sinceLastFrameNanos()));
            }
        } finally {
            limitLock.unlock();
        }
    }

    /**
     * The transport's idle bound under an idle timeout of {@code milliseconds} set on a session whose last frame went
     * {@code quietNanos} ago: {@link Duration#ZERO}, no bound, for none; otherwise twice the timeout and that quiet
     * time, and {@link #TRANSPORT_IDLE_MARGIN}. This session's timer counts the new timeout from the call, the
     * transport from its last activity, which is no earlier than the last frame; it pings a quiet peer at half its
     * bound. So its ping comes, and its bound expires, after this session's timer closed the session, also when the
     * timeout is set on a session already quiet, from any thread: a timeout the application sets stays the plain one
     * of the API, with no ping, and the transport's bound is left as a backstop.
     */
    static Duration transportIdleTimeout(long milliseconds, long quietNanos) {
        return milliseconds > 0
                ? Duration.ofMillis(milliseconds).plusNanos(Math.max(0, quietNanos)).multipliedBy(2)
                        .plus(TRANSPORT_IDLE_MARGIN)
                : Duration.ZERO;
    }

    @Override
    public void setMaxBinaryMessageBufferSize(int length) {
        changeLimits(() -> maxBinaryMessageBufferSize = length);
    }

    @Override
    public int getMaxBinaryMessageBufferSize() {
        return maxBinaryMessageBufferSize;
    }

    @Override
    public void setMaxTextMessageBufferSize(int length) {
        changeLimits(() -> maxTextMessageBufferSize = length);
    }

    /**
     * Runs {@code change} on the message limits, then gives the transport, once it is set, the longest message this
     * session accepts, so that it holds none this session would refuse (BUG-20261203-20 of Chappe): the binary limit,
     * or the text limit at 3 bytes per character, the most a UTF-16 character takes in UTF-8. The session still
     * checks each message against its own limits. Under {@link #limitLock}: the bound computed last is the one the
     * transport keeps.
     */
    private void changeLimits(Runnable change) {
        limitLock.lock();
        try {
            change.run();
            WebSocketPeer transport = peer.get();
            if (transport == null) {
                return;
            }
            long text = 3L * Math.max(0, maxTextMessageBufferSize);
            long longest = Math.max(text, Math.max(0, maxBinaryMessageBufferSize));
            transport.maxMessageSize((int) Math.min(Integer.MAX_VALUE, longest));
        } finally {
            limitLock.unlock();
        }
    }

    @Override
    public int getMaxTextMessageBufferSize() {
        return maxTextMessageBufferSize;
    }

    @Override
    public RemoteEndpoint.Async getAsyncRemote() {
        return asyncRemote;
    }

    @Override
    public RemoteEndpoint.Basic getBasicRemote() {
        return basicRemote;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public void close() throws IOException {
        close(new CloseReason(CloseCodes.NORMAL_CLOSURE, ""));
    }

    /**
     * Starts the closing handshake with {@code closeReason}, which {@code Endpoint.onClose} then
     * reports: a close of the application keeps its code, 1001 included. A code the protocol does not
     * allow on the wire is sent as 1000. No effect once the session is closing or closed.
     */
    @Override
    public void close(CloseReason closeReason) throws IOException {
        close(closeReason, closeReason);
    }

    /**
     * Sends {@code wire} to the peer, unless the session is closing or closed, and gives {@code reported} to
     * {@code Endpoint.onClose} unless the transport answers that another Close came first: a Close of the peer, or
     * the undeploy's, that comes between the check of {@link WebSocketPeer#isOpen()} and the send leaves this Close
     * unsent, and {@code onClose} reports that Close (WEBSOCKET.md section 5.4). A write that fails keeps
     * {@code reported} unless the transport reports a Close of the peer; a close still in flight keeps it only
     * against a bare cut ({@link #keepsLocalReason}). A close interrupted before it wrote anything never started:
     * it leaves no reason behind, so a later close still sends its frame, and the {@link InterruptedIOException}
     * reaches the caller, its interrupt status set. {@link #onClose} waits for the answer when it comes meanwhile;
     * no lock is held while the transport writes.
     *
     * <p>A close whose frame has not gone out {@link #closeTimeout} after it started, held behind a send to a peer
     * that reads at a trickle, cuts the connection ({@link #cutAfterCloseTimeout}): it is then over as a close whose
     * write failed, so this side closed first and keeps {@code reported}, and the transport reports the cut, which
     * ends the session. The call returns once the transport lets it go, which the cut does at once.
     */
    private void close(CloseReason wire, CloseReason reported) throws IOException {
        WebSocketPeer current = peer.get();
        if (current == null || !startClose(current, reported)) {
            return;
        }
        // The first answer settles the close: the transport's, or the cut of the close timeout.
        AtomicBoolean answered = new AtomicBoolean();
        CountDownLatch returned = new CountDownLatch(1);
        cutAfterCloseTimeout(current, answered, returned);
        CloseOutcome outcome = CloseOutcome.FAILED;
        try {
            outcome = current.close(wireCode(wire.getCloseCode().getCode()),
                    Objects.requireNonNullElse(wire.getReasonPhrase(), ""))
                    ? CloseOutcome.SENT : CloseOutcome.ANOTHER_FIRST;
        } catch (InterruptedIOException e) {
            // Interrupted before it wrote anything (WebSocketPeer.close): that close never started. A
            // SocketTimeoutException is a failed write like any other: the connection is gone.
            if (!(e instanceof SocketTimeoutException)) {
                outcome = CloseOutcome.NOT_STARTED;
            }
            throw e;
        } finally {
            returned.countDown();
            if (answered.compareAndSet(false, true)) {
                settleClose(outcome);
            }
        }
    }

    /**
     * Starts the watch of a close in flight on a virtual thread of its own: when the close has not returned within
     * {@link #closeTimeout}, that close is over as one whose write failed, and the connection is cut
     * ({@link WebSocketPeer#abort()}), which fails the send that held the Close frame and lets the close return. A
     * close that returned first, or a timeout that is not positive, cuts nothing.
     */
    private void cutAfterCloseTimeout(WebSocketPeer current, AtomicBoolean answered, CountDownLatch returned) {
        Duration timeout = closeTimeout;
        if (!timeout.isPositive()) {
            return;
        }
        Thread.ofVirtual().name("foy-websocket-close-timeout-" + id).start(() -> {
            try {
                if (returned.await(timeout.toNanos(), TimeUnit.NANOSECONDS) || !answered.compareAndSet(false, true)) {
                    return;
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
            settleClose(CloseOutcome.FAILED);
            LOG.log(System.Logger.Level.WARNING, () -> "The Close frame of the WebSocket session " + id
                    + " waited " + timeout.toMillis() + " ms behind a send its peer does not read: the connection"
                    + " is cut without it");
            current.abort();
        });
    }

    /** How a close of this side ended, for {@link #settleClose}. */
    private enum CloseOutcome {
        /** The transport sent its Close frame: this side closed first. */
        SENT,
        /** Another Close went out or came in first: the transport's report gives the reason. */
        ANOTHER_FIRST,
        /** The write of its Close frame failed: this side closed first, and the connection broke under it. */
        FAILED,
        /** Interrupted before anything was written: as if it never started, so a later close may still. */
        NOT_STARTED
    }

    /**
     * Whether a close of this side may start: the session is neither closing nor closed, and no close of this side
     * started before; marks it in flight with {@code reported}.
     */
    private boolean startClose(WebSocketPeer current, CloseReason reported) {
        closeLock.lock();
        try {
            if (closed.get() || closing || localClose != null || !current.isOpen()) {
                return false;
            }
            closing = true;
            localClose = reported;
            return true;
        } finally {
            closeLock.unlock();
        }
    }

    /**
     * The close in flight is over with {@code outcome}: a close whose frame went out, or whose write failed, keeps
     * {@link #localClose}; one that another Close came before, or that never started, drops it.
     */
    private void settleClose(CloseOutcome outcome) {
        closeLock.lock();
        try {
            closing = false;
            switch (outcome) {
                case SENT -> localCloseSent = true;
                case FAILED -> localCloseFailed = true;
                case ANOTHER_FIRST, NOT_STARTED -> localClose = null;
            }
            closeAnswered.signalAll();
        } finally {
            closeLock.unlock();
        }
    }

    /**
     * Under {@link #closeLock}: waits for the answer of a close in flight once it is decided ({@link #onClose}), or
     * when the transport reports a close it names, which a close of this side that failed in its write came before,
     * at most {@link #closeAnswerWait}; an interrupt ends the wait too, and stays set.
     */
    private void awaitCloseAnswer(int code, String reason) {
        WebSocketPeer current = peer.get();
        long left = closeAnswerWait.toNanos();
        while (closing && (!current.isOpen() || namedByTheTransport(code, reason)) && left > 0) {
            try {
                left = closeAnswered.awaitNanos(left);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Under {@link #closeLock}: whether {@code Endpoint.onClose} hears {@link #localClose} rather than the end the
     * transport reports with {@code code} and {@code reason}.
     */
    private boolean keepsLocalReason(int code, String reason) {
        if (localClose == null || localCloseSent) {
            return localClose != null;
        }
        if (code != CloseCodes.CLOSED_ABNORMALLY.getCode()) {
            return false; // the transport read a Close of the peer before this side's answered
        }
        return localCloseFailed || !namedByTheTransport(code, reason);
    }

    /** Whether the transport reports a close it initiated and names (1006 with a reason), not a bare cut. */
    private static boolean namedByTheTransport(int code, String reason) {
        return code == CloseCodes.CLOSED_ABNORMALLY.getCode() && reason != null && !reason.isEmpty();
    }

    /** Whether the transport answered that this side's Close went out. */
    private boolean closedFirst() {
        closeLock.lock();
        try {
            return localCloseSent;
        } finally {
            closeLock.unlock();
        }
    }

    /** The handshake's absolute request URI, context path and query string included. */
    @Override
    public URI getRequestURI() {
        return request.uri();
    }

    @Override
    public Map<String, List<String>> getRequestParameterMap() {
        return request.parameters();
    }

    @Override
    public String getQueryString() {
        return request.queryString();
    }

    @Override
    public Map<String, String> getPathParameters() {
        return request.pathParameters();
    }

    /**
     * This connection's user properties: the copy of the registered config's ones that
     * {@code modifyHandshake} filled, the same map as the config given to {@code onOpen}, which
     * also answers the remote and the local address ({@link ConnectionProperties}).
     */
    @Override
    public Map<String, Object> getUserProperties() {
        return config.getUserProperties();
    }

    /**
     * The principal of the handshake; {@code null} once the HTTP session that authenticated it ended or logged out,
     * as the session then closes with 1008.
     */
    @Override
    public Principal getUserPrincipal() {
        return loginEnded.get() ? null : request.principal();
    }

    // ---------------------------------------------------------------- the HTTP session of the handshake

    /** The HTTP session that holds the login of the handshake, {@code null} for none. */
    HttpSession authenticatingHttpSession() {
        return request.login();
    }

    /** How many times the HTTP session of the handshake had logged out when the handshake built this session. */
    long logoutsAtHandshake() {
        return request.logouts();
    }

    /** The id under which the container watches the HTTP session of the handshake, {@code null} for none. */
    String watchedUnder() {
        return watchedUnder;
    }

    void watchedUnder(String id) {
        watchedUnder = id;
    }

    /**
     * The HTTP session that authenticated this session ended (invalidated or expired): the principal ends at once,
     * and the session closes with 1008 on a thread of its own, so that the thread ending the HTTP session never waits
     * for a peer that does not read. {@code Endpoint.onClose} hears 1006 with the same reason, as for every close of
     * the container. Once: a later call does nothing.
     */
    void httpSessionEnded() {
        loginEnded(HTTP_SESSION_ENDED);
    }

    /**
     * The HTTP session that authenticated this session logged out and stays valid (BUG-20261212-11): as
     * {@link #httpSessionEnded()}, with the reason {@code the user logged out}.
     */
    void loggedOut() {
        loginEnded(LOGGED_OUT);
    }

    /** The principal ends at once, and the session closes with {@code reason} on a thread of its own. Once. */
    private void loginEnded(CloseReason reason) {
        if (!loginEnded.compareAndSet(false, true)) {
            return;
        }
        applicationThread("foy-websocket-session-end-", () -> closeByContainer(reason)).start();
    }

    /** The open sessions of the same registered endpoint configuration, this one included while it is open. */
    @Override
    public Set<Session> getOpenSessions() {
        return container.openSessions(config.scope());
    }

    // ---------------------------------------------------------------- for the remotes

    /** Writes a message in one piece, as {@link #write} does, once no other message is being sent. */
    void writeMessage(Frame frame) throws IOException {
        sendTurn.run(SendTurn.Message.WHOLE, true, () -> write(frame));
    }

    /** Writes a part of a message, as {@link #write} does, once no other message is being sent. */
    void writePart(SendTurn.Message message, boolean last, Frame frame) throws IOException {
        sendTurn.run(message, last, () -> write(frame));
    }

    /**
     * Writes {@code frame}, blocking until it is written.
     *
     * @throws IOException when the session is not open, or the transport cannot write
     */
    void write(Frame frame) throws IOException {
        WebSocketPeer current = peer.get();
        if (current == null || closed.get()) {
            throw new IOException("The WebSocket session " + id + " is not open");
        }
        frame.writeTo(current);
        timer.touch();
    }

    /**
     * The message {@code sendObject} sends for {@code data}, a {@code String} or a {@code ByteBuffer}
     * ({@link Coders#encode(Object)}).
     */
    Object encode(Object data) throws EncodeException, IOException {
        return coders.encode(data);
    }

    SessionTimer timer() {
        return timer;
    }

    /** An unstarted virtual thread running {@code task} with the application's class loader as context loader. */
    Thread applicationThread(String prefix, Runnable task) {
        Thread thread = Thread.ofVirtual().name(prefix + id).unstarted(task);
        ClassLoader loader = applicationLoader;
        if (loader != null) {
            thread.setContextClassLoader(loader);
        }
        return thread;
    }

    /**
     * A close the container initiates: the peer reads {@code wire}, and {@code Endpoint.onClose} hears 1006
     * with the same reason, never sent on the wire (Jakarta WebSocket 2.2 section 2.1.5). A close that fails
     * leaves the transport to end the connection.
     *
     * @param wire the code and the reason of the Close frame, the reason at most 123 bytes in UTF-8
     */
    void closeByContainer(CloseReason wire) {
        closeByContainer(wire, new CloseReason(CloseCodes.CLOSED_ABNORMALLY, wire.getReasonPhrase()));
    }

    /**
     * Closes for a message over the session's maximum. The endpoint hears the 1009 the peer reads, not the 1006 of the
     * other closes of the container: the TCK asks for it.
     */
    private void closeForAMessageTooBig(CloseReason reason) {
        messageRefused = true;
        closeByContainer(reason, reason);
    }

    private void closeByContainer(CloseReason wire, CloseReason local) {
        try {
            close(wire, local);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, () -> "Closing the WebSocket session " + id + " failed", e);
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The idle timeout, or the first half of the container's default one: then the peer is pinged, and the rest of
     * the timeout counts from now. It ends the session when the peer sent nothing since the ping.
     */
    private void idleTimedOut() {
        long timeout = maxIdleTimeout;
        if (keepAlive && !pingUnanswered && timeout > 0) {
            pingUnanswered = true;
            timer.idle(timeout - timeout / 2);
            keepAlivePing();
            return;
        }
        closeByContainer(new CloseReason(CloseCodes.GOING_AWAY, "idle timeout"));
    }

    /**
     * Pings the peer on a thread of its own, so a peer that does not read never holds the timer. The ping is not
     * activity: only what the peer sends back is.
     */
    private void keepAlivePing() {
        WebSocketPeer current = peer.get();
        if (current == null || closed.get()) {
            return;
        }
        applicationThread("foy-websocket-keep-alive-", () -> {
            try {
                current.sendPing(ByteBuffer.wrap(KEEP_ALIVE));
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, () -> "The keep-alive ping of the WebSocket session " + id
                        + " failed", e);
            }
        }).start();
    }

    /** A message on its way to its handler, decoded if need be. */
    @FunctionalInterface
    private interface Delivery {
        void run() throws DecodeException, IOException;
    }

    /**
     * Runs a delivery to a message handler; a handler or a decoder that throws is reported, and the session stays
     * open.
     */
    private void deliver(Delivery delivery) {
        container.inRequestContext(() -> run(delivery));
    }

    private void run(Delivery delivery) {
        try {
            delivery.run();
        } catch (DecodeException | IOException | RuntimeException e) {
            endpoint.onError(this, e);
        }
    }

    /** The code as the API knows it; a code outside its list (none reaches here from the transport) as is. */
    private static CloseReason.CloseCode closeCode(int code) {
        try {
            return CloseCodes.getCloseCode(code);
        } catch (IllegalArgumentException _) {
            return () -> code;
        }
    }

    /** {@code code} when RFC 6455 allows it in a close frame, else 1000. */
    static int wireCode(int code) {
        boolean allowed = (code >= 1000 && code <= 1003) || (code >= 1007 && code <= 1014)
                || (code >= 3000 && code <= 4999);
        return allowed ? code : CloseCodes.NORMAL_CLOSURE.getCode();
    }

    /** The remaining bytes of {@code data}, copied; its position is unchanged. */
    static byte[] bytesOf(ByteBuffer data) {
        byte[] bytes = new byte[data.remaining()];
        data.duplicate().get(bytes);
        return bytes;
    }

    /**
     * {@code value}, checked.
     *
     * @throws IllegalArgumentException when it is {@code null}, as the remotes' sends specify
     */
    static <T> T required(T value, String what) {
        if (value == null) {
            throw new IllegalArgumentException("The " + what + " to send is null");
        }
        return value;
    }

    // ---------------------------------------------------------------- nested types

    /** One outgoing message, as both remotes send it. */
    @FunctionalInterface
    interface Frame {

        void writeTo(WebSocketPeer peer) throws IOException;

        static Frame text(String text) {
            required(text, "text");
            return peer -> peer.sendText(text);
        }

        static Frame binary(ByteBuffer data) {
            required(data, "data");
            return peer -> peer.sendBinary(data);
        }

        /** The frame of an encoded object, a {@code String} or a {@code ByteBuffer} ({@link Coders#encode(Object)}). */
        static Frame of(Object message) {
            return message instanceof String text ? text(text) : binary((ByteBuffer) message);
        }
    }

    /** What both remotes share: pings and pongs, written at once, and no batching. */
    abstract static class Remote implements RemoteEndpoint {

        protected final FoySession session;

        Remote(FoySession session) {
            this.session = session;
        }

        private static ByteBuffer controlPayload(ByteBuffer data) {
            if (required(data, "application data").remaining() > MAX_CONTROL_PAYLOAD) {
                throw new IllegalArgumentException("The application data of a ping or a pong is at most "
                        + MAX_CONTROL_PAYLOAD + " bytes, not " + data.remaining());
            }
            return data;
        }

        /** Sends a ping, blocking until it is written; the pong reaches the pong handler. */
        @Override
        public void sendPing(ByteBuffer applicationData) throws IOException {
            ByteBuffer payload = controlPayload(applicationData);
            session.write(peer -> peer.sendPing(payload));
        }

        /** Sends an unsolicited pong, blocking until it is written. */
        @Override
        public void sendPong(ByteBuffer applicationData) throws IOException {
            ByteBuffer payload = controlPayload(applicationData);
            session.write(peer -> peer.sendPong(payload));
        }

        @Override
        public void setBatchingAllowed(boolean allowed) {
            // no batching: every send is written at once
        }

        @Override
        public boolean getBatchingAllowed() {
            return false;
        }

        @Override
        public void flushBatch() {
            // nothing is ever batched
        }
    }
}
