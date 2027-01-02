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

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.ConnectionUpgrade;
import io.vidocq.transport.chappe.api.FileBody;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.OpenFiles;
import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;
import io.vidocq.transport.chappe.api.RequestContext;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.Takeover;
import io.vidocq.transport.chappe.api.internal.HandlerFailureLog;
import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.api.internal.LogText;
import io.vidocq.transport.chappe.api.internal.TakeoverRefusalLog;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.http.internal.Causes;
import io.vidocq.transport.chappe.http.internal.ContentLengths;
import io.vidocq.transport.chappe.http.internal.HostSyntax;
import io.vidocq.transport.chappe.http.internal.Http2Fields;
import io.vidocq.transport.chappe.http.internal.Http2ServerResources;
import io.vidocq.transport.chappe.http.internal.HttpTokens;
import io.vidocq.transport.chappe.http.internal.LingeringClose;
import io.vidocq.transport.chappe.http.internal.OrphanedHandlers;
import io.vidocq.transport.chappe.http.internal.PeerBudget;
import io.vidocq.transport.chappe.http.internal.RequestTargets;
import io.vidocq.transport.chappe.http.takeover.Http1Takeover;
import io.vidocq.transport.chappe.http.takeover.Http2Takeover;

/**
 * HTTP/2 connection handler — one instance per connection,
 * executed in a dedicated virtual thread.
 *
 * <p>Implements the HTTP/2 frame reading loop (RFC 9113),
 * dispatching each stream to a separate virtual thread for processing.
 */
public final class Http2Connection {

    private static final System.Logger LOG = System.getLogger(Http2Connection.class.getName());

    private static final byte[] CLIENT_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static final int WRITE_BUFFER_SIZE = 16_384;
    private static final int DATA_CHUNK_SIZE = 8_192;
    private static final int DEFAULT_WINDOW = 65_535;

    /**
     * What the connection window is divided by to give the bytes owed to the peer's connection window that make a
     * WINDOW_UPDATE: an eighth of it, 32,767 bytes of the 262,140 of the window of the releases before it was
     * configurable ({@code ServerConfig.http2ConnectionWindow}), 128 KiB of the 1 MiB of the default. Never less than
     * {@link #CONNECTION_WINDOW_MIN_CREDIT}.
     */
    private static final int CONNECTION_WINDOW_UPDATE_DIVISOR = 8;

    /** Below this much window left, the peer cannot send a frame: what is owed to it is given back at once. */
    private static final int CONNECTION_WINDOW_LOW = 16_384;

    /**
     * What is owed to the peer's connection window gives a WINDOW_UPDATE of at least this much, as long as the peer
     * holds some window: a reader of single bytes makes none per byte. The peer that holds none is given back what is
     * owed, whatever it is.
     */
    private static final int CONNECTION_WINDOW_MIN_CREDIT = 1_024;

    /** How many reset stream ids are remembered, so the frames the peer already sent on them are ignored. */
    private static final int REMEMBERED_RESET_STREAMS = 256;

    /**
     * The resets of running streams the peer may cause at once: its RST_STREAM on a stream whose
     * handler runs (Rapid Reset, CVE-2023-44487), or a stream error the server answers with
     * RST_STREAM (MadeYouReset, CVE-2025-8671). Four times SETTINGS_MAX_CONCURRENT_STREAMS: a client
     * may cancel every stream it has open a few times in a row (BUG-20261203-19).
     */
    static final int PEER_RESET_BURST = 400;

    /** The resets of running streams the peer may cause per second, once its burst is spent. */
    static final int PEER_RESETS_PER_SECOND = 100;

    /**
     * The frames the peer may send at once that make the server work and serve no request
     * (BUG-20261204-03, the CVE-2019-9512 to 9518 class): PING and SETTINGS, each acknowledged; a
     * DATA frame of no flow-controlled byte, which no window bounds; DATA on a closed stream this
     * endpoint no longer remembers, answered with RST_STREAM; a stream opened past
     * SETTINGS_MAX_CONCURRENT_STREAMS; a PRIORITY frame, whose signal is ignored (BUG-20261210-141).
     * Far above what a client sends at the start of a connection, or in a burst of keep-alive PINGs.
     */
    static final int CONTROL_FRAME_BURST = 1_000;

    /** Those frames per second, once the burst is spent. */
    static final int CONTROL_FRAMES_PER_SECOND = 100;

    /**
     * The streams the peer may open within its limit and get refused at once: the handlers of its
     * reset streams, or of its ended connections, still hold their places (BUG-20261204-02). A client
     * retries them, so the bound is generous; a peer that sends streams it knows are refused, each
     * answered with RST_STREAM, still meets it.
     */
    static final int REFUSED_STREAM_BURST = 10_000;

    /** Those refusals per second, once the burst is spent. */
    static final int REFUSED_STREAMS_PER_SECOND = 1_000;

    /**
     * The DATA frame a stream waits for before it sends less than it has to: unless what is left
     * to write is smaller, a stream sends once its window holds this, or half the peer's
     * SETTINGS_INITIAL_WINDOW_SIZE when that is less (see {@link #sendFloor}). Opened a byte at a
     * time, by WINDOW_UPDATE or by SETTINGS for every stream at once, a window would otherwise make
     * each stream write and flush a DATA frame per byte (BUG-20261204-03).
     */
    static final int MIN_DATA_FRAME = 1_024;

    /**
     * The file bodies a connection has open at once: a response that sends a file holds a descriptor while it is
     * sent, and a peer may leave its windows nearly closed for as long as {@code writeTimeout} lets a stream wait; the
     * other streams with a file wait for a permit, holding nothing (BUG-20270101-106).
     */
    static final int MAX_OPEN_FILE_BODIES = 16;

    private final Semaphore fileBodyPermits = new Semaphore(MAX_OPEN_FILE_BODIES);

    /**
     * What a handler of this connection takes a file from ({@code Request#openFiles()}): a place of the permits above,
     * which it keeps until the body of the file ends, and a place of the server, for all its connections
     * (BUG-20270102-06).
     */
    private final OpenFiles openFiles;

    /** Longest wait applied, about 73 years: the saturation the other timeouts apply (CHAPPE-022). */
    private static final long MAX_WAIT_NANOS = Long.MAX_VALUE / 4;

    /**
     * The per-field allowance added to maxHeaderSize for the advertised header-list limit: RFC 9113
     * §6.5.2 counts 32 octets of overhead per field, HTTP/1.1 counts {@code ": "} and CRLF, and the
     * HTTP/1.1 parser accepts up to 100 fields.
     */
    private static final int HEADER_LIST_FIELD_ALLOWANCE = 32 * 100;

    /** The floor of the encoded header block cap (HEADERS plus CONTINUATION). */
    private static final int MIN_HEADER_BLOCK_CAP = 64 * 1024;

    /** The floor of the decoded header list cap. */
    private static final int MIN_DECODED_HEADER_LIST_CAP = 256 * 1024;

    private static final StatusCode REQUEST_HEADER_FIELDS_TOO_LARGE =
            StatusCode.of(431, "Request Header Fields Too Large");

    // --- Connection ---
    private final ReadableByteChannel readChannel;
    private final WritableByteChannel writeChannel;
    private final Handler handler;

    /** Runs the handler of each stream, a task per stream (BUG-20261209-113). */
    private final Executor streamExecutor;

    private final ServerConfig config;

    /** Connection metadata copied into every stream's request. */
    private final ConnectionInfo connectionInfo;

    /**
     * What the protocol modules keep for the whole connection, by type, created when first asked: the inflated bytes
     * the gRPC calls of the connection share, for one (BUG-20261204-04).
     */
    private final ConcurrentHashMap<Class<?>, Object> attachments = new ConcurrentHashMap<>(2);

    // --- Buffers ---
    private final ByteBuffer readBuffer;
    private final ByteBuffer writeBuffer;

    // --- Codec ---
    private final Http2FrameReader frameReader;
    private final Http2FrameWriter frameWriter;
    private final HpackDecoder hpackDecoder;
    private final HpackEncoder hpackEncoder;

    // --- Settings ---
    private final Http2Settings localSettings;
    private Http2Settings remoteSettings = Http2Settings.DEFAULT;

    // Header-list limits (CHAPPE-032). The advertised SETTINGS_MAX_HEADER_LIST_SIZE is the soft
    // limit: a list past it gets 431 on its stream. Past the hard caps the peer is abusive and the
    // connection ends with GOAWAY(ENHANCE_YOUR_CALM): the encoded block (a CONTINUATION flood,
    // CHAPPE-024) and the decoded list (an HPACK amplification).
    private final int headerBlockCap;

    // --- Streams ---
    private final ConcurrentHashMap<Integer, Http2Stream> streams = new ConcurrentHashMap<>();
    private volatile int lastStreamId = 0;
    // Whether this endpoint's GOAWAY went out, on any thread: nothing more is served, and the close lingers
    // (BUG-20261211-05, BUG-20261211-13).
    private volatile boolean goawaySent = false;

    // Whether the peer sent a GOAWAY: each one after the first is a control frame (connection thread only).
    private boolean goawayReceived;

    // Whether the peer ended the connection with a GOAWAY of an error: the frame loop ends (connection thread only).
    private boolean peerFailed;

    // Open once the frame loop has ended and close() runs: a thread that sent a GOAWAY waits for it, then leaves the
    // lingering close to it (BUG-20261211-13).
    private final CountDownLatch frameLoopEnded = new CountDownLatch(1);

    // Streams this endpoint reset or refused: frames already in flight on them are ignored (RFC 9113 §5.1)
    private final ResetStreams resetStreams = new ResetStreams(REMEMBERED_RESET_STREAMS);

    // The handler threads still running, a stream reset or not: a reset drops the stream from the
    // map, not its handler, so they count against SETTINGS_MAX_CONCURRENT_STREAMS (BUG-20261203-19).
    private final AtomicInteger runningHandlers = new AtomicInteger();

    // The handlers of the server's ended connections, by peer, and this connection's peer: the handlers
    // still running when the connection ends are charged to it until they return (BUG-20261204-02).
    private final OrphanedHandlers orphanedHandlers;
    private final Object peer;

    // What the streams of the process hold queued and unread of their request bodies: shared by every connection
    // (BUG-20270102-03); a test gives a budget of its own.
    private Http2RequestBodyBudget requestBodyBudget = Http2RequestBodyBudget.shared();

    // Guards the move of the running handlers to the ledger at the end of the connection against
    // a handler returning at the same time: each is charged and released once, or neither.
    private final ReentrantLock handlersLock = new ReentrantLock();
    private boolean handlersOrphaned; // guarded by handlersLock

    // The handlers still running after their stream closed, whose place among the running handlers was given back
    // when their END_STREAM went out: at most SETTINGS_MAX_CONCURRENT_STREAMS of them (BUG-20261211-06).
    private int tailHandlers; // guarded by handlersLock

    // The token bucket of the resets of running streams the peer causes (connection thread only).
    private final PeerBudget peerResets = new PeerBudget(PEER_RESET_BURST, PEER_RESETS_PER_SECOND);

    // The token bucket of the frames that serve no request (connection thread only, BUG-20261204-03).
    private final PeerBudget controlFrames = new PeerBudget(CONTROL_FRAME_BURST, CONTROL_FRAMES_PER_SECOND);

    // The token bucket of the streams refused within the peer's limit (connection thread only).
    private final PeerBudget refusedStreams = new PeerBudget(REFUSED_STREAM_BURST, REFUSED_STREAMS_PER_SECOND);

    // The DATA frames the server had written when it answered the last PING: a PING that follows
    // new DATA is free (connection thread only).
    private long dataFramesAtLastPing;

    // The frames of an unknown type the streams the peer opened give back: one per stream served, at most
    // one per stream it may have open (connection thread only, BUG-20261211-51).
    private int unknownFramesGivenBack;

    // How long a response waits for a closed send window, from writeTimeout; 0: no bound.
    private final long windowWaitNanos;

    // The bytes the peer's connection WINDOW_UPDATEs credited in all: 1 KiB of them restarts a sender's wait.
    private final AtomicLong connectionWindowCredited = new AtomicLong();

    // Under connectionSendLock: the senders waiting for the connection window, since when one has, the time they
    // waited before that since the last progress, and what was credited then (BUG-20261210-82).
    private int connectionWindowWaiters;

    /** Under {@code connectionSendLock}: the floor ({@link #sendFloor}) each sender waiting for the window waits for. */
    private final TreeMap<Integer, Integer> connectionWaiterFloors = new TreeMap<>();

    private long connectionStallSince;
    private long connectionStallNanos;
    private long stallProgressCredited;

    // Set once a stalled connection window ends the connection, so a single GOAWAY goes out.
    private final AtomicBoolean windowStallClosing = new AtomicBoolean();

    // The graceful end the server asks when it stops (BUG-20261211-65): asked, then begun once this endpoint's
    // SETTINGS went out (its GOAWAY may not come before them); open once the connection closed. The GOAWAY of the
    // stop flushed, the connection closes as soon as no stream is served, without a lingering close.
    private final AtomicBoolean shutdownAsked = new AtomicBoolean();
    private final AtomicBoolean drainBegun = new AtomicBoolean();
    private volatile boolean stopGoawaySent;
    private volatile boolean settingsSent;
    private final CountDownLatch drained = new CountDownLatch(1);

    // --- Flow control (connection) ---
    // The connection receive window, ServerConfig.http2ConnectionWindow: opened at the start of the connection, it
    // bounds what a connection buffers of request bodies nobody reads. It is given back as the application reads those
    // bodies, not as DATA arrives, so a client cannot pin more than this, whatever its number of streams.
    private final int connectionWindow;
    // The bytes owed to the peer that make a WINDOW_UPDATE of the connection window: an eighth of it.
    private final int connectionWindowUpdateThreshold;
    private final AtomicInteger connectionRecvWindow;
    // The bytes of the connection receive window consumed or dropped, not yet given back to the peer.
    private final AtomicInteger connectionWindowOwed = new AtomicInteger();
    // Set when the connection closes: no WINDOW_UPDATE is written after it, for the bodies its streams drop.
    private volatile boolean closing;
    private final AtomicInteger connectionSendWindow = new AtomicInteger(65_535);
    private final ReentrantLock connectionSendLock = new ReentrantLock();
    private final Condition connectionSendWindowAvailable = connectionSendLock.newCondition();

    // --- CONTINUATION state ---
    private int expectingContinuationForStream = -1;

    // The stream whose header block awaits CONTINUATION frames. A block of a stream that is not served
    // (reset or refused, before or while the block arrives) is still decoded, for the HPACK context.
    private Http2Stream pendingHeaderBlock;

    // The frame headers of the pending block's empty CONTINUATION frames, charged against headerBlockCap:
    // an endless run of them adds nothing to the block, yet each costs a frame (BUG-20261203-23).
    private int pendingContinuationOverhead;

    // --- Deadlines (BUG-20261203-23) ---
    // idleTimeout while no stream is served, readTimeout for a frame or a header block once begun.
    private final Http2Deadlines deadlines;

    // Whether writes are bounded by writeTimeout: the GOAWAY of a deadline is sent only then, as an
    // unbounded write to a peer that does not read would keep the connection forever.
    private final boolean boundedWrites;

    /**
     * Creates a new cleartext (h2c) HTTP/2 connection.
     *
     * @param channel    the socket channel for the connection
     * @param handler    the application handler
     * @param config     the server configuration
     * @param readBuffer the pre-filled read buffer (from protocol sniffing)
     */
    public Http2Connection(SocketChannel channel, Handler handler, ServerConfig config, ByteBuffer readBuffer) {
        this(channel, channel, ConnectionInfo.of(channel, null), handler, config, readBuffer);
    }

    /**
     * Constructor accepting separate channels (for TLS via SslHandler) and the connection
     * metadata every stream's request reports. The handlers this connection leaves running when it
     * ends are counted by no other connection: Chappe's own server shares one ledger of them between
     * its connections, through a constructor only {@code io.vidocq.transport.chappe.core} can call.
     */
    public Http2Connection(
            ReadableByteChannel readChannel,
            WritableByteChannel writeChannel,
            ConnectionInfo connectionInfo,
            Handler handler,
            ServerConfig config,
            ByteBuffer readBuffer) {
        this(readChannel, writeChannel, connectionInfo, handler, config, readBuffer, new OrphanedHandlers());
    }

    /**
     * Constructor of a server's connection: the handlers it leaves running when it ends are charged
     * to its peer in {@code orphanedHandlers}, shared by every connection of the server, and its
     * peer's charge bounds the streams it admits (BUG-20261204-02). The type of
     * {@code orphanedHandlers} is exported to {@code io.vidocq.transport.chappe.core} alone, so no other module
     * can call this constructor.
     */
    public Http2Connection(
            ReadableByteChannel readChannel,
            WritableByteChannel writeChannel,
            ConnectionInfo connectionInfo,
            Handler handler,
            ServerConfig config,
            ByteBuffer readBuffer,
            OrphanedHandlers orphanedHandlers) {
        this(
                readChannel,
                writeChannel,
                connectionInfo,
                handler,
                config,
                readBuffer,
                new Http2ServerResources(orphanedHandlers, Http2Connection::startStreamThread));
    }

    /**
     * Constructor of a server's connection: the handlers it leaves running are charged as above, and its stream
     * handlers run on the executor of {@code server}, one task per stream: the server's executor, so that stopping
     * the server interrupts them and waits for them, as it does for the connections themselves (BUG-20261209-113).
     * The executor must run each task on a thread of its own: a handler may block. A task it rejects (the server
     * stopping) is a stream refused, RST_STREAM(REFUSED_STREAM). The type of {@code server} is exported to
     * {@code io.vidocq.transport.chappe.core} alone, so no other module can call this constructor.
     */
    public Http2Connection(
            ReadableByteChannel readChannel,
            WritableByteChannel writeChannel,
            ConnectionInfo connectionInfo,
            Handler handler,
            ServerConfig config,
            ByteBuffer readBuffer,
            Http2ServerResources server) {
        this.streamExecutor = server.streamExecutor();
        this.openFiles = OpenFiles.of(fileBodyPermits).and(server.openFiles());
        this.orphanedHandlers = server.orphanedHandlers();
        this.peer = connectionInfo == null ? null : OrphanedHandlers.peerOf(connectionInfo.remoteAddress());
        this.readChannel = readChannel;
        this.writeChannel = writeChannel;
        this.connectionInfo = connectionInfo;
        this.handler = handler;
        this.config = config;
        this.readBuffer = readBuffer;
        this.writeBuffer = ByteBuffer.allocateDirect(WRITE_BUFFER_SIZE);
        this.deadlines = new Http2Deadlines(
                boundNanos(config.idleTimeout()), boundNanos(config.readTimeout()), this::endOnDeadline);
        this.frameReader = new Http2FrameReader(readBuffer, readChannel, deadlines::frameBegun);
        // A flush stalled past writeTimeout closes the write channel, which is the transport: the
        // SocketChannel for h2c, the SslHandler for TLS. The close fails every writer and the frame
        // loop's read, and close() then cancels every stream.
        this.frameWriter = new Http2FrameWriter(
                writeBuffer,
                writeChannel,
                Http2FrameWriter.DEFAULT_MAX_FRAME_SIZE,
                config.writeTimeout(),
                writeChannel);
        int headerListLimit = headerListLimit(config.maxHeaderSize());
        // config.http2StreamWindow() is the receive window of each stream: it goes out as SETTINGS_INITIAL_WINDOW_SIZE
        this.localSettings = Http2Settings.serverDefaults(headerListLimit, config.http2StreamWindow());
        this.connectionWindow = config.http2ConnectionWindow();
        this.connectionWindowUpdateThreshold =
                Math.max(CONNECTION_WINDOW_MIN_CREDIT, connectionWindow / CONNECTION_WINDOW_UPDATE_DIVISOR);
        this.connectionRecvWindow = new AtomicInteger(connectionWindow);
        this.headerBlockCap = Math.max(saturatedTimes(headerListLimit, 4), MIN_HEADER_BLOCK_CAP);
        this.hpackDecoder = new HpackDecoder(
                localSettings.headerTableSize(),
                headerListLimit,
                Math.max(saturatedTimes(headerListLimit, 8), MIN_DECODED_HEADER_LIST_CAP));
        this.hpackEncoder = new HpackEncoder();
        this.windowWaitNanos = boundNanos(config.writeTimeout());
        this.boundedWrites = windowWaitNanos > 0;
    }

    /** Charges the request bodies this connection's streams queue to {@code budget}, before its first stream opens. */
    // package-private for Http2RequestBodyBudgetTest
    void requestBodyBudget(Http2RequestBodyBudget budget) {
        this.requestBodyBudget = budget;
    }

    /** Runs a stream's task on a virtual thread of its own: the executor of a connection no server owns. */
    private static void startStreamThread(Runnable task) {
        Thread.ofVirtual().name("chappe-h2-stream").start(task);
    }

    /** {@code timeout} in nanoseconds, saturated; 0 for no bound ({@code null}, zero or negative). */
    private static long boundNanos(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) return 0;
        try {
            return Math.min(timeout.toNanos(), MAX_WAIT_NANOS);
        } catch (ArithmeticException _) {
            return MAX_WAIT_NANOS;
        }
    }

    /**
     * The object of {@code type} the streams of this connection share, {@code create}d the first time a stream asks:
     * how a protocol module keeps state per connection without the transport knowing its types. The streams of a
     * connection run on threads of their own: {@code create} runs once, and the object must be safe to share.
     */
    public <T> T attachment(Class<T> type, Supplier<? extends T> create) {
        return type.cast(attachments.computeIfAbsent(type, _ -> create.get()));
    }

    /** The settings of the server this connection belongs to. */
    public ServerConfig config() {
        return config;
    }

    /**
     * Main entry point — executed in a virtual thread.
     * <ol>
     *   <li>Validates the client preface</li>
     *   <li>Sends our SETTINGS</li>
     *   <li>Reads the SETTINGS frame that ends the client preface</li>
     *   <li>Enters the frame loop</li>
     * </ol>
     * From the start, the connection ends {@code idleTimeout} after it last served a stream, and a
     * frame or a header block once begun must end within {@code readTimeout} (BUG-20261203-23).
     */
    public void run() {
        try {
            deadlines.start();
            validateClientPreface();
            frameWriter.writeSettings(localSettings);
            settingsSent = true;
            if (shutdownAsked.get()) drain();
            readPrefaceSettings();
            // Opens the connection window to its size, once the client's SETTINGS were acknowledged: the peer sends no
            // more than the default until it reads this. A window of the default size opens nothing: a WINDOW_UPDATE
            // of 0 is a protocol error (RFC 9113 §6.9).
            if (connectionWindow > DEFAULT_WINDOW) frameWriter.writeWindowUpdate(0, connectionWindow - DEFAULT_WINDOW);
            frameLoop();
        } catch (Http2ConnectionException e) {
            sendGoaway(e.errorCode());
        } catch (IOException _) {
            // Lost connection
        } catch (RuntimeException e) {
            // A defect on the frame loop must still end the connection cleanly (CHAPPE-033):
            // malformed input is turned into a protocol error before it gets here. Its message may
            // hold request bytes: one escaped line at WARNING, the stack trace at DEBUG (BUG-20261210-33).
            LOG.log(System.Logger.Level.WARNING, frameLoopFailure(e));
            LOG.log(System.Logger.Level.DEBUG, "HTTP/2 frame loop failure", e);
            sendGoaway(Http2ErrorCode.INTERNAL_ERROR);
        } finally {
            close();
        }
    }

    /** The most characters of an exception message a WARNING line of the frame loop carries. */
    private static final int LOGGED_MESSAGE_MAX = 256;

    /**
     * The WARNING line of a failure of the frame loop: the exception's class and its message, each character outside
     * printable ASCII escaped ({@code \r}, {@code \n}, {@code \t}, {@code \xHH}, {@code \}{@code uHHHH}, a
     * backslash doubled) and the message cut after {@value #LOGGED_MESSAGE_MAX} characters. The message may hold
     * bytes of the request: written as is, a CR LF in it forged log lines (BUG-20261210-33).
     */
    static String frameLoopFailure(RuntimeException e) {
        var line = new StringBuilder("HTTP/2 frame loop failed, closing the connection: ")
                .append(e.getClass().getName());
        String message = e.getMessage();
        if (message == null) return line.toString();
        line.append(": ");
        LogText.appendEscaped(line, message, LOGGED_MESSAGE_MAX);
        return line.toString();
    }

    // -------------------------------------------------------------------------
    // Main loop
    // -------------------------------------------------------------------------

    /**
     * Reads and handles frames until this endpoint's GOAWAY goes out or the peer's GOAWAY of an error comes in. A
     * GOAWAY of this endpoint is sent on a connection error, which ends the loop, or by another thread: at a deadline
     * or on a connection window the peer keeps closed (BUG-20261211-13). Then the frame read meanwhile is not handled:
     * nothing more is served, and {@link #close()} drains what the peer still sends. Of those, only the GOAWAY of an
     * idle connection is NO_ERROR, sent while no stream is served: no stream in flight is left to complete. The GOAWAY
     * of a server that stops ({@link #shutdownGracefully}) does not end the loop: the streams in flight need the
     * peer's frames to complete, and the loop ends at the idle deadline that follows the last (BUG-20261211-65).
     */
    private void frameLoop() throws IOException {
        while (!goawaySent && !peerFailed) {
            // Frames are read against the limit this endpoint advertised, which the read buffer
            // holds; the peer's SETTINGS_MAX_FRAME_SIZE bounds only what is sent to it (RFC 9113
            // §4.2, BUG-20261203-15).
            Http2Frame frame = readFrame();
            if (goawaySent) return;
            // The reader skips a PRIORITY frame (null)
            if (frame != null) handleFrame(frame);
            else handlePriority();
            endFrame();
        }
    }

    /**
     * The client preface ends with a SETTINGS frame, not an acknowledgement (RFC 9113 §3.4): any
     * other first frame is an invalid preface, a connection error PROTOCOL_ERROR.
     */
    private void readPrefaceSettings() throws IOException {
        Http2Frame frame = readFrame();
        if (!(frame instanceof Http2Frame.SettingsFrame settings) || settings.ack()) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "The client connection preface must end with a SETTINGS frame");
        }
        handleFrame(frame);
        endFrame();
    }

    /**
     * Reads the next frame under the frame bound (BUG-20261203-23): the reader starts the clock once
     * the frame has begun, and so does this method at once while a header block awaits CONTINUATION,
     * with what is left of the block's budget. The clock stops as soon as the frame is read: the time
     * the server spends handling it, an ACK waiting for the frame writer included, is not the peer's.
     */
    private Http2Frame readFrame() throws IOException {
        if (expectingContinuationForStream >= 0) deadlines.frameBegun();
        Http2Frame frame = frameReader.readFrame(localSettings.maxFrameSize());
        deadlines.frameRead();
        return frame;
    }

    /** A frame was handled: unless it left a header block awaiting CONTINUATION, the next one gets a whole budget. */
    private void endFrame() {
        if (expectingContinuationForStream < 0) deadlines.frameEnded();
    }

    /** Any frame but the CONTINUATION of the pending header block is a connection error PROTOCOL_ERROR (§6.10). */
    private Http2ConnectionException continuationExpected() {
        return new Http2ConnectionException(
                Http2ErrorCode.PROTOCOL_ERROR, "Expected CONTINUATION for stream " + expectingContinuationForStream);
    }

    /**
     * A PRIORITY frame the reader skipped: its signal is deprecated, and ignored (RFC 9113 §5.3.2), but not its frame
     * rules. Between a HEADERS frame and its CONTINUATION it is a connection error PROTOCOL_ERROR, as any other frame
     * (§6.10, BUG-20261210-43). Of a length other than 5, a stream error FRAME_SIZE_ERROR (§6.3, BUG-20261210-42);
     * one that makes its stream depend on itself, a stream error PROTOCOL_ERROR (§5.3.1, BUG-20261211-02). For either,
     * an open stream is reset as for any error of the peer; a closed one gets RST_STREAM, counted as a frame that
     * serves no request; one never opened, on which RST_STREAM may not be sent (§5.1), ends the connection, as
     * §5.4.1 allows. The reader has refused one on stream 0 already (BUG-20261210-41). A valid one serves no request,
     * and a peer may send it on any stream, idle ones included (§6.3): it counts as a control frame, or a flood of
     * them would cost the server a read each without any bound (BUG-20261210-141).
     */
    private void handlePriority() throws IOException {
        if (expectingContinuationForStream >= 0) throw continuationExpected();
        Http2ErrorCode error = frameReader.priorityError();
        if (error == null) {
            countControlFrame();
            return;
        }
        streamErrorOfPeer(frameReader.priorityStream(), error, "PRIORITY");
    }

    private void handleFrame(Http2Frame frame) throws IOException {
        // CONTINUATION state enforcement (RFC 9113 §6.10)
        if (expectingContinuationForStream >= 0) {
            if (!(frame instanceof Http2Frame.ContinuationFrame cont)
                    || cont.streamId() != expectingContinuationForStream) {
                throw continuationExpected();
            }
            handleContinuation(cont);
            return;
        }

        switch (frame) {
            case Http2Frame.DataFrame f -> handleData(f);
            case Http2Frame.HeadersFrame f -> handleHeaders(f);
            case Http2Frame.RstStreamFrame f -> handleRstStream(f);
            case Http2Frame.SettingsFrame f -> handleSettings(f);
            case Http2Frame.PingFrame f -> handlePing(f);
            case Http2Frame.GoawayFrame f -> handleGoaway(f);
            case Http2Frame.WindowUpdateFrame f -> handleWindowUpdate(f);
            case Http2Frame.ContinuationFrame _ ->
                throw new Http2ConnectionException(Http2ErrorCode.PROTOCOL_ERROR, "Unexpected CONTINUATION frame");
            case Http2Frame.UnknownFrame f -> handleOtherFrame(f);
        }
    }

    /**
     * A frame the reader has no type for. A PUSH_PROMISE is a connection error PROTOCOL_ERROR: a client cannot push
     * (RFC 9113 §8.4); it was ignored as a frame of an unknown type (BUG-20261211-04). A frame of an unknown type is
     * ignored (§4.1, §5.5), on any stream, so that the protocol can be extended; it serves no request, so it counts
     * as a control frame, or a flood of them would cost the server a read each without any bound (BUG-20261211-12).
     * Each stream the peer opened and the server serves gives one back, as DATA does for a PING: a client of RFC 9218
     * sends a {@code PRIORITY_UPDATE} with each request, and a long connection of them was cut once the burst ran out
     * (BUG-20261211-51). A flood without streams still runs into the budget.
     */
    private void handleOtherFrame(Http2Frame.UnknownFrame frame) throws Http2ConnectionException {
        if (frame.type() == Http2Frame.TYPE_PUSH_PROMISE) {
            throw new Http2ConnectionException(Http2ErrorCode.PROTOCOL_ERROR, "PUSH_PROMISE frame from a client");
        }
        if (unknownFramesGivenBack > 0) unknownFramesGivenBack--;
        else countControlFrame();
    }

    // -------------------------------------------------------------------------
    // Frame-type handlers
    // -------------------------------------------------------------------------

    private void handleSettings(Http2Frame.SettingsFrame frame) throws IOException {
        if (frame.ack()) return;

        if (frame.streamId() != 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "SETTINGS frame on non-zero stream " + frame.streamId());
        }
        countControlFrame(); // acknowledged, and may walk every stream (CVE-2019-9515)

        var payload = frame.payload();
        Http2Settings oldSettings = remoteSettings;
        // A value out of its range is a connection error, the settings left as they were (§6.5.2).
        remoteSettings = remoteSettings.applyFrom(payload, payload.remaining());
        // The peer's HEADER_TABLE_SIZE bounds our encoder's table. Our decoder keeps the size we
        // advertise, which only the peer's size updates can lower (RFC 7541 §4.2, CHAPPE-033).
        hpackEncoder.applyPeerMaxTableSize(remoteSettings.headerTableSize());

        // Propagate INITIAL_WINDOW_SIZE change to all open streams (RFC 9113 §6.9.2). A window
        // taken past 2^31-1 is a connection error FLOW_CONTROL_ERROR; computed in a long, so the
        // sum cannot wrap around into a negative window (BUG-20261203-15). Checked and applied in one
        // compare-and-set per stream: a sender giving back a reservation may add to a window meanwhile
        // (BUG-20261204-06). The connection ends on the error, so a change applied to some streams
        // before it does not matter.
        long delta = (long) remoteSettings.initialWindowSize() - oldSettings.initialWindowSize();
        if (delta != 0) {
            for (var stream : streams.values()) {
                if (!stream.creditSendWindow(delta)) {
                    throw new Http2ConnectionException(
                            Http2ErrorCode.FLOW_CONTROL_ERROR,
                            "SETTINGS_INITIAL_WINDOW_SIZE takes the window of stream " + stream.streamId()
                                    + " past 2^31-1");
                }
            }
        }

        if (delta != 0)
            wakeConnectionWindowWaiters(); // a sender waiting for the connection window computes its floor again
        frameWriter.writeSettingsAck();
    }

    private void handlePing(Http2Frame.PingFrame frame) throws IOException {
        if (frame.ack()) return;

        if (frame.streamId() != 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "PING frame on non-zero stream " + frame.streamId());
        }
        // Acknowledged (CVE-2019-9512). Free when the server wrote DATA since it answered the last
        // one, as gRPC servers allow: a gRPC client pings as it receives DATA, to measure the
        // bandwidth-delay product, one PING outstanding at a time.
        long dataFrames = frameWriter.dataFramesWritten();
        if (dataFrames == dataFramesAtLastPing) countControlFrame();
        dataFramesAtLastPing = dataFrames;

        frameWriter.writePingAck(frame.opaqueData());
    }

    private void handleHeaders(Http2Frame.HeadersFrame frame) throws IOException {
        int streamId = frame.streamId();
        // A stream cannot depend on itself (RFC 9113 §5.3.1): a stream error PROTOCOL_ERROR. The block is still
        // decoded: it may update the HPACK dynamic table (BUG-20261211-02).
        boolean selfDependent = frame.priority() && frame.streamDependency() == streamId;

        // Existing stream -> trailers (RFC 9113 §8.1); END_STREAM must be set.
        var existing = streams.get(streamId);
        if (existing != null) {
            if (selfDependent) {
                discardHeaderBlock(streamId, frame);
                resetForPeerError(existing, Http2ErrorCode.PROTOCOL_ERROR);
            } else {
                handleTrailers(existing, frame);
            }
            return;
        }

        // A stream this endpoint reset: the peer may have sent HEADERS (trailers) before it saw the
        // RST_STREAM. Ignored, but decoded: the block may update the HPACK dynamic table (§5.1). A frame that serves
        // no request, and the peer may repeat it as long as the id is remembered: it counts against the budget
        // (BUG-20261219-19).
        if (resetStreams.contains(streamId)) {
            countControlFrame();
            discardHeaderBlock(streamId, frame);
            return;
        }

        // Stream ID must be odd (client-initiated) and greater than lastStreamId
        if (streamId % 2 == 0 || streamId <= lastStreamId) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "Invalid stream ID: " + streamId + " (last=" + lastStreamId + ")");
        }
        lastStreamId = streamId;
        if (selfDependent) {
            countControlFrame(); // a RST_STREAM that serves no request, as a refused stream's
            resetNewStream(frame, Http2ErrorCode.PROTOCOL_ERROR);
            return;
        }

        // Check max concurrent streams (our limit, not the client's). A stream reset by the peer
        // (Rapid Reset, CVE-2023-44487) or by this endpoint for the peer's error (MadeYouReset,
        // CVE-2025-8671) has left the map, but its handler may still run: it keeps its place until
        // the handler ends (BUG-20261203-19). The handlers the peer left running on its ended
        // connections take places too, past one connection's worth (BUG-20261204-02).
        int max = localSettings.maxConcurrentStreams();
        boolean overLimit = openStreams(max) >= max;
        if (overLimit || runningHandlers.get() >= handlerPlaces(max)) {
            refuseStream(frame, overLimit);
            return;
        }

        // Create and register the stream
        var stream = new Http2Stream(
                streamId,
                localSettings.initialWindowSize(),
                remoteSettings.initialWindowSize(),
                config.readTimeout(),
                increment -> creditStreamWindow(streamId, increment));
        stream.connectionCredit(this::creditConnectionWindow);
        stream.bodyBudget(requestBodyBudget, peer);
        stream.request().initConnectionInfo(connectionInfo);
        stream.request().initOpenFiles(openFiles);
        stream.request().initStreamId(streamId);
        // Its response ended: its handler's place is given back before the peer can see it, within a bound
        // (BUG-20261211-06).
        stream.onEndStreamSent(() -> moveToTail(stream, max));
        // maxRequestSize caps the body; a call routed to a gRPC handler is exempted at dispatch (CHAPPE-025).
        stream.bodyLimit(config.maxRequestSize());
        stream.open();
        streams.put(streamId, stream);
        unknownFramesGivenBack = Math.min(unknownFramesGivenBack + 1, max);

        // Begin header accumulation
        boundHeaderBlock(0, frame.headerBlock().remaining());
        stream.beginHeaders(frame.headerBlock(), frame.endStream());

        if (frame.endHeaders()) {
            completeHeaders(stream);
        } else {
            awaitContinuation(stream);
        }
    }

    /** HEADERS on a stream still known: trailers (RFC 9113 §8.1), END_STREAM must be set. */
    private void handleTrailers(Http2Stream existing, Http2Frame.HeadersFrame frame) throws IOException {
        int streamId = frame.streamId();
        if (remoteEnded(existing)) {
            // The request already ended: the stream is half-closed (remote), and HEADERS on it is
            // a stream error STREAM_CLOSED (RFC 9113 §5.1), as DATA is. Taken as trailers again,
            // each one queued an end marker for as long as the handler ran (BUG-20261203-19).
            // The block is still decoded: it may update the HPACK dynamic table (§4.3).
            discardHeaderBlock(streamId, frame);
            resetForPeerError(existing, Http2ErrorCode.STREAM_CLOSED);
            return;
        }
        if (!frame.endStream()) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "Trailers HEADERS frame without END_STREAM on stream " + streamId);
        }
        boundHeaderBlock(0, frame.headerBlock().remaining());
        existing.markTrailers();
        existing.beginHeaders(frame.headerBlock(), true);
        if (frame.endHeaders()) {
            completeHeaders(existing);
        } else {
            awaitContinuation(existing);
        }
    }

    /**
     * Refuses the stream of {@code frame}. It costs a RST_STREAM and serves nothing. One past the
     * streams the peer was allowed open ({@code overLimit}) is its doing, and a frame of the budget;
     * one refused for handlers that run on after their stream was reset, or after their connection
     * ended, is a client retrying, and counts against a far larger budget.
     */
    private void refuseStream(Http2Frame.HeadersFrame frame, boolean overLimit) throws IOException {
        if (overLimit) countControlFrame();
        else countRefusal();
        resetNewStream(frame, Http2ErrorCode.REFUSED_STREAM);
    }

    /** Resets the stream {@code frame} opens with {@code error}, before it is served. */
    private void resetNewStream(Http2Frame.HeadersFrame frame, Http2ErrorCode error) throws IOException {
        resetStreams.add(frame.streamId()); // the DATA the client already sent on it is ignored
        frameWriter.writeRstStream(frame.streamId(), error);
        discardHeaderBlock(frame.streamId(), frame); // still decoded: it may update the HPACK dynamic table
    }

    /**
     * Decodes and drops the header block of a stream that is not served (reset or refused). HPACK is
     * connection state: skipping a block that inserts into the dynamic table would desynchronise every
     * later block (RFC 7541 §2.3.2, RFC 9113 §4.3).
     */
    private void discardHeaderBlock(int streamId, Http2Frame.HeadersFrame frame) throws Http2ConnectionException {
        boundHeaderBlock(0, frame.headerBlock().remaining());
        var discarded = new Http2Stream(streamId, 0, 0);
        discarded.beginHeaders(frame.headerBlock(), frame.endStream());
        if (frame.endHeaders()) {
            decodeUnserved(discarded);
        } else {
            awaitContinuation(discarded);
        }
    }

    /**
     * The advertised SETTINGS_MAX_HEADER_LIST_SIZE: {@code maxHeaderSize + 32 * 100}, saturated, so a
     * header section HTTP/1.1 accepts fits once measured as RFC 9113 §6.5.2 does (CHAPPE-032).
     */
    private static int headerListLimit(int maxHeaderSize) {
        long limit = (long) Math.max(maxHeaderSize, 0) + HEADER_LIST_FIELD_ALLOWANCE;
        return (int) Math.min(limit, Integer.MAX_VALUE);
    }

    private static int saturatedTimes(int value, int factor) {
        return (int) Math.min((long) value * factor, Integer.MAX_VALUE);
    }

    /**
     * Refuses a header block (HEADERS plus CONTINUATION) that would grow past the encoded cap, max(4
     * x the advertised SETTINGS_MAX_HEADER_LIST_SIZE, 64 KiB), before a byte of {@code fragment} is
     * buffered, so a CONTINUATION flood never grows the heap past it (the CVE-2024-27316 class,
     * CHAPPE-024). The block cannot be decoded piecemeal, and RFC 9113 §10.5.1 requires it be
     * processed unless the connection is closed: the connection is closed, with ENHANCE_YOUR_CALM
     * (§10.5, the code the HPACK decoder uses for a decoded list past its hard cap). A block between
     * the advertised limit and this cap is decoded, and its stream gets 431 (CHAPPE-032).
     */
    private void boundHeaderBlock(int accumulated, int fragment) throws Http2ConnectionException {
        int limit = headerBlockCap;
        if (fragment > limit - accumulated) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.ENHANCE_YOUR_CALM, "Header block exceeds the cap of " + limit + " bytes");
        }
    }

    /** The header block of {@code stream} continues in CONTINUATION frames (RFC 9113 §6.10). */
    private void awaitContinuation(Http2Stream stream) {
        pendingHeaderBlock = stream;
        expectingContinuationForStream = stream.streamId();
        pendingContinuationOverhead = 0;
    }

    private void handleContinuation(Http2Frame.ContinuationFrame frame) throws IOException {
        // frameLoop has checked that the frame continues the pending block, on its stream.
        var stream = pendingHeaderBlock;
        // An empty CONTINUATION is charged its frame header, so a run of them cannot go on forever; a
        // fragment of at least one byte is already bounded by its own bytes.
        int fragment = frame.headerBlock().remaining();
        int charge = fragment == 0 ? Http2FrameReader.FRAME_HEADER_SIZE : fragment;
        boundHeaderBlock(stream.headerBlockSize() + pendingContinuationOverhead, charge);
        if (fragment == 0) pendingContinuationOverhead += charge;
        stream.appendHeaderFragment(frame.headerBlock());
        if (!frame.endHeaders()) return;

        expectingContinuationForStream = -1;
        pendingHeaderBlock = null;
        if (streams.get(stream.streamId()) == stream) {
            completeHeaders(stream);
        } else {
            // Not served: refused or reset before its block began, or reset while it was arriving
            // (an early response ending the stream between a trailer HEADERS and its CONTINUATION).
            // Decoded all the same, for the HPACK context (§5.1, §4.3).
            decodeUnserved(stream);
        }
    }

    /**
     * Decodes and drops the header block of a stream that is not served, for the HPACK context. Only
     * the hard cap applies: whether the list is past the advertised limit does not matter, since
     * nothing answers the stream (no 431).
     */
    private void decodeUnserved(Http2Stream stream) throws Http2ConnectionException {
        hpackDecoder.decode(stream.completeHeaderBlock(), (name, value) -> {}); // past the soft limit: ignored
    }

    private static final String GRPC_CONTENT_TYPE = "application/grpc";

    /**
     * {@code 413} for a request whose {@code content-length} is past {@code maxRequestSize}, before the handler runs and
     * before a byte of its body is read, as over HTTP/1.1; it used to reach the handler, and its stream was reset only
     * once the DATA went past the limit (BUG-20261210-46). A gRPC call ({@code application/grpc...}) is left to its
     * route, which alone exempts it from the limit (CHAPPE-025): its content type can only take the request past this
     * early answer, never past the limit, which its DATA still meet. {@code null} when the request may be served.
     */
    private StatusCode declaredLengthRefusal(HttpRequestImpl request, long declared) {
        if (declared <= config.maxRequestSize()) return null;
        for (int i = 0; i < request.headerCount(); i++) {
            String value = request.headerValue(i);
            if ("content-type".equals(request.headerName(i))
                    && value.regionMatches(true, 0, GRPC_CONTENT_TYPE, 0, GRPC_CONTENT_TYPE.length())) {
                return null;
            }
        }
        return StatusCode.PAYLOAD_TOO_LARGE;
    }

    /**
     * The status the request of {@code stream} is refused with, {@code null} when the handler may serve it: see
     * {@link #refusalOf}, then {@link #declaredLengthRefusal}. Its {@code content-length} is recorded on the stream.
     */
    private StatusCode requestRefusal(Http2Stream stream, boolean withinLimit) throws MalformedRequestException {
        var request = stream.request();
        StatusCode refusal = refusalOf(request, withinLimit);
        if (!withinLimit) return refusal;
        long declared = declareLength(stream);
        return refusal != null ? refusal : declaredLengthRefusal(request, declared);
    }

    private void completeHeaders(Http2Stream stream) throws IOException {
        ByteBuffer headerBlock = stream.completeHeaderBlock();

        if (stream.inTrailers()) {
            completeTrailers(stream, headerBlock);
            return;
        }

        // Initial HEADERS: decode directly into request.
        var req = stream.request();
        boolean withinLimit = hpackDecoder.decode(headerBlock, req::addHeader);

        StatusCode refusal;
        try {
            refusal = requestRefusal(stream, withinLimit);
        } catch (MalformedRequestException _) {
            // A malformed request is a stream error PROTOCOL_ERROR (RFC 9113 §8.1.1): no handler, and the DATA
            // already on its way is ignored (BUG-20261210-32).
            resetForPeerError(stream, Http2ErrorCode.PROTOCOL_ERROR);
            return;
        }

        // Half-close remote if END_STREAM was set on HEADERS. The body, empty, ends here too: a reader of it (a
        // gRPC call reads the stream's body whatever the HEADERS said) sees its end at once instead of waiting
        // for a DATA frame that never comes.
        boolean hasBody = !stream.headersEndStream();
        if (!hasBody) {
            stream.signalEndStream();
            stream.halfCloseRemote();
        }

        // Dispatch in a dedicated virtual thread. Whether a body follows is decided here, from the
        // HEADERS frame: by the time the thread runs, a DATA frame carrying END_STREAM may already
        // have half-closed the stream, and its body must not be lost (CHAPPE-016).
        int streamId = stream.streamId();
        Runnable task =
                refusal == null ? () -> dispatchStream(stream, hasBody) : () -> refuse(stream, hasBody, refusal);
        // A served stream holds the connection past idleTimeout until its handler ends. Once a deadline
        // passed the connection is ending, its GOAWAY maybe sent: the stream is not served, and the
        // close cancels it (BUG-20261203-23).
        if (!deadlines.streamServed(streamId)) {
            // The server stops: a stream past the last its GOAWAY named is refused, which a client may retry
            // (RFC 9113 §6.8, BUG-20261211-65). It costs a RST_STREAM and serves nothing: a client that goes on
            // opening them after the GOAWAY counts against the budget (BUG-20261219-19). Otherwise a deadline
            // passed, and the close cancels it.
            if (drainBegun.get()) {
                countControlFrame();
                resetStream(stream, Http2ErrorCode.REFUSED_STREAM);
            }
            return;
        }
        // Counted from here to the end of the handler, whatever happens to the stream (BUG-20261203-19).
        runningHandlers.incrementAndGet();
        stream.takePlace();
        boolean started = false;
        try {
            streamExecutor.execute(() -> {
                try {
                    Thread.currentThread().setName("chappe-h2-stream-" + streamId);
                    task.run();
                } finally {
                    handlerEnded(stream);
                }
            });
            started = true;
        } catch (RejectedExecutionException _) {
            // The server is stopping: the stream is refused, which a client may retry (RFC 9113 §8.7).
            resetStream(stream, Http2ErrorCode.REFUSED_STREAM);
        } finally {
            // A thread that could not start runs no handler: its place is given back at once.
            if (!started) handlerEnded(stream);
        }
    }

    /** Trailers: decoded into a separate {@link Headers.Builder} and attached to the request. */
    private void completeTrailers(Http2Stream stream, ByteBuffer headerBlock) throws IOException {
        var trailers = new TrailerSink();
        boolean withinLimit = hpackDecoder.decode(headerBlock, trailers);
        if (!withinLimit) {
            // Trailers past the advertised limit: the response may already be under way, so no
            // 431; a stream error, and the connection lives on (CHAPPE-032). Fields past the
            // limit never reach the sink, so a pseudo-header among them goes undetected: the
            // stream is reset all the same, only with ENHANCE_YOUR_CALM, not PROTOCOL_ERROR.
            resetForPeerError(stream, Http2ErrorCode.ENHANCE_YOUR_CALM);
            return;
        }
        if (trailers.malformed || !stream.agreesWithDeclaredLength(0, true)) {
            // A malformed message is a stream error PROTOCOL_ERROR (RFC 9113 §8.1.1): the handler never sees
            // its trailers, and its body read fails (BUG-20261209-117). So is a body that ends short of its
            // content-length (BUG-20261210-34).
            resetForPeerError(stream, Http2ErrorCode.PROTOCOL_ERROR);
            return;
        }
        stream.request().setTrailers(trailers.fields.build());
        // Trailers always carry END_STREAM.
        stream.signalEndStream();
        stream.halfCloseRemote();
    }

    /**
     * How many handlers this connection may run: {@code max}, less the handlers its peer left
     * running on ended connections beyond {@code max} of them, or beyond the allowance the system
     * property {@value OrphanedHandlers#ALLOWANCE_PROPERTY} sets (BUG-20261204-02). A client that loses
     * a connection full of running calls and reconnects is served at once; a peer that keeps closing
     * its connections soon finds no place, until its handlers return. A stream past it is refused
     * (REFUSED_STREAM), which a client may retry.
     */
    private int handlerPlaces(int max) {
        return max - orphanedHandlers.placesTaken(peer, max);
    }

    /** A stream's handler ended, or never started: it leaves the running handlers and the streams served. */
    private void handlerEnded(Http2Stream stream) {
        releasePlace(stream);
        deadlines.streamEnded();
    }

    /**
     * The response of {@code stream} sends END_STREAM: its handler leaves the running handlers for the tail, the
     * handlers that run on after their stream closed (its body released, its stream dropped), while the tail holds
     * fewer than {@code max}. A peer that opens a stream as soon as it reads the END_STREAM of another is within its
     * limit, and was refused while that handler's thread was on its way out. Past the bound the handler keeps its place
     * until its thread ends, so a connection runs at most {@code 2 * max} handlers (BUG-20261211-06).
     */
    private void moveToTail(Http2Stream stream, int max) {
        handlersLock.lock();
        try {
            if (tailHandlers < max && stream.moveToTail()) {
                runningHandlers.decrementAndGet();
                tailHandlers++;
            }
        } finally {
            handlersLock.unlock();
        }
    }

    /**
     * The handler of {@code stream} ended, or never started: it gives back the place it held, among the running
     * handlers or in the tail, once, and the charge of its ended connection's peer with it.
     */
    private void releasePlace(Http2Stream stream) {
        handlersLock.lock();
        try {
            var held = stream.releasePlace();
            if (held == Http2Stream.Place.RUNNING) runningHandlers.decrementAndGet();
            if (held == Http2Stream.Place.TAIL) tailHandlers--;
            boolean gaveBack = held == Http2Stream.Place.RUNNING || held == Http2Stream.Place.TAIL;
            if (gaveBack && handlersOrphaned) orphanedHandlers.release(peer);
        } finally {
            handlersLock.unlock();
        }
    }

    /**
     * The streams that count against SETTINGS_MAX_CONCURRENT_STREAMS (RFC 9113 §5.1.2): those open or half-closed.
     * A stream whose request ended and whose END_STREAM was sent is closed, though its handler's thread may not have
     * dropped it from the map yet (BUG-20261211-06). The map is walked only once it holds {@code max} streams, and
     * holds at most {@code 3 * max}: the streams that count, and the closed ones, whose handlers each hold a place among
     * the running handlers or in the tail, {@code max} of each.
     */
    private int openStreams(int max) {
        int size = streams.size();
        if (size < max) return size;
        int open = 0;
        for (var stream : streams.values()) {
            if (!stream.isEndStreamSent() || !remoteEnded(stream)) open++;
        }
        return open;
    }

    /**
     * The connection ended: the handlers still running are charged to its peer until each returns
     * (BUG-20261204-02). They are neither interrupted nor waited for: a handler is application code,
     * in the middle of work an interrupt could leave half done (stopping the server does interrupt them,
     * through the executor that runs them). Their streams are cancelled, so a
     * handler that reads its body or writes its response stops there. No handler starts after this:
     * only the frame loop, which has ended, starts them.
     */
    private void orphanRunningHandlers() {
        handlersLock.lock();
        try {
            handlersOrphaned = true;
            orphanedHandlers.charge(peer, runningHandlers.get() + tailHandlers);
        } finally {
            handlersLock.unlock();
        }
    }

    private void handleData(Http2Frame.DataFrame frame) throws IOException {
        int streamId = frame.streamId();
        int flowLength = flowControlledLength(frame);
        int dataLength = frame.data().remaining();
        var stream = streams.get(streamId);
        if (stream == null) {
            discardData(streamId, flowLength, dataLength);
            return;
        }
        // A DATA frame that carries no data byte and does not end the request: padding or not, no window bounds a
        // run of them, as the padding is given back at once (CVE-2019-9518). One that ends it comes once per stream.
        if (dataLength == 0 && !frame.endStream()) countControlFrame();
        // Every DATA frame counts against the connection window, whatever its stream (§6.9).
        consumeConnectionWindow(flowLength);
        if (remoteEnded(stream)) {
            // The request already ended: the stream is half-closed (remote), or closed and not yet
            // dropped. DATA on it is a stream error STREAM_CLOSED (RFC 9113 §5.1, §6.1).
            resetForPeerError(stream, Http2ErrorCode.STREAM_CLOSED);
            creditConnectionWindow(flowLength);
            return;
        }

        // The stream window is credited back only as the body is read (Http2Stream.bodyBytesConsumed), and so is the
        // connection window for the bytes that stay queued (Http2Stream.bodyRead): what a connection buffers of
        // requests nobody reads is bounded by its window, not by its window times its streams (CHAPPE-024). What is
        // not queued, padding and the body dropped, gives its room back at once.
        if (resetForRefusedData(stream, flowLength, dataLength, frame.endStream())) return;
        stream.consumeRecvWindow(flowLength);

        if (stream.bodyTooLarge()) {
            // Rejected for going past maxRequestSize: dropped, and not credited back to the stream
            // window, so the client stops at it (CHAPPE-025).
            if (frame.endStream()) {
                stream.signalEndStream();
                stream.halfCloseRemote();
            }
            creditConnectionWindow(flowLength);
            return;
        }
        if (stream.exceedsBodyLimit(dataLength) && stream.passBodyLimit()) {
            // Past maxRequestSize once the response is on its way: too late for a 413 (CHAPPE-025).
            resetStream(stream, Http2ErrorCode.CANCEL);
            creditConnectionWindow(flowLength);
            return;
        }
        // Copied by the stream, into the free room of its last unread buffer first (BUG-20261210-92); dropped if the
        // response rejected the body since the limit check above (BUG-20261210-94).
        int queued = dataLength > 0 ? stream.offerData(frame.data()) : 0;
        if (queued == Http2Stream.OVER_BUDGET) {
            // What the streams of the server, or of this client address, hold unread is past the request body budget:
            // the stream is reset, and the bytes of the frame were queued nowhere.
            resetStream(stream, Http2ErrorCode.ENHANCE_YOUR_CALM);
            creditConnectionWindow(flowLength);
            return;
        }
        // Padding is flow-controlled but never read: give it back to the stream at once.
        stream.bodyBytesConsumed(flowLength - dataLength);

        if (frame.endStream()) {
            stream.signalEndStream();
            stream.halfCloseRemote();
        }
        creditConnectionWindow(flowLength - queued);
    }

    /**
     * Resets {@code stream} for a DATA frame the peer may not send on it, before any of its bytes reach the body: one
     * that overruns the stream window (RFC 9113 §6.9.1), FLOW_CONTROL_ERROR, or one that takes the body past its
     * {@code content-length}, or ends it short of it, a malformed request (§8.1.1), PROTOCOL_ERROR (BUG-20261210-34).
     * A stream error: the connection lives on.
     *
     * @return whether the stream was reset
     */
    private boolean resetForRefusedData(Http2Stream stream, int flowLength, int dataLength, boolean endStream)
            throws IOException {
        Http2ErrorCode error;
        if (flowLength > stream.recvWindow()) error = Http2ErrorCode.FLOW_CONTROL_ERROR;
        else if (!stream.agreesWithDeclaredLength(dataLength, endStream)) error = Http2ErrorCode.PROTOCOL_ERROR;
        else return false;
        resetForPeerError(stream, error);
        creditConnectionWindow(flowLength);
        return true;
    }

    /**
     * Sends the stream WINDOW_UPDATE the body reader earned by consuming bytes, unless the stream is
     * gone or reset. Under the stream's reset lock, which {@link #writeRstStream} holds from the
     * cancellation to the RST_STREAM: no WINDOW_UPDATE follows a RST_STREAM this endpoint sent (RFC
     * 9113 §5.1).
     */
    private void creditStreamWindow(int streamId, int increment) {
        var stream = streams.get(streamId);
        if (stream == null) return;
        var lock = stream.resetLock();
        lock.lock();
        try {
            if (stream.isCancelled() || stream.isResetSent()) return;
            frameWriter.writeWindowUpdate(streamId, increment);
        } catch (IOException _) {
            // connection lost: the reader fails when the connection cancels its stream
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes RST_STREAM for {@code stream} under its reset lock, after cancelling it if {@code cancel}:
     * a body reader crediting the window concurrently either wrote its WINDOW_UPDATE before, or sees
     * the reset and writes none. A stream already reset gets no second RST_STREAM (RFC 9113 §5.1):
     * the reset paths race (an early response's NO_ERROR on the handler thread, the body cap's CANCEL
     * on the connection thread), and the first one wins (CHAPPE-025). The response body of a
     * cancelled stream is released once the lock is let go: {@link Body#release()} is application
     * code, and one that blocks must not hold the lock.
     */
    private void writeRstStream(Http2Stream stream, Http2ErrorCode error, boolean cancel) throws IOException {
        var lock = stream.resetLock();
        lock.lock();
        try {
            if (cancel) {
                stream.cancelKeepingResponseBody();
                wakeConnectionWindowWaiters();
            }
            if (!stream.markResetSent()) return;
            frameWriter.writeRstStream(stream.streamId(), error);
        } finally {
            lock.unlock();
            if (cancel) stream.releaseResponseBody();
        }
    }

    /**
     * Counts {@code flowLength} against the connection receive window. A peer sending past it is a
     * connection error FLOW_CONTROL_ERROR (RFC 9113 §6.9.1): the window is credited on receipt, so a
     * peer that honours its WINDOW_UPDATEs never gets there.
     */
    private void consumeConnectionWindow(int flowLength) throws Http2ConnectionException {
        if (flowLength > connectionRecvWindow.get()) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FLOW_CONTROL_ERROR, "DATA past the connection flow-control window");
        }
        connectionRecvWindow.addAndGet(-flowLength);
    }

    /**
     * Whether the peer ended its side of {@code stream}: END_STREAM on its HEADERS, its last DATA or
     * its trailers. Both are volatile flags set by the connection thread; read from either thread.
     */
    private static boolean remoteEnded(Http2Stream stream) {
        return stream.headersEndStream() || stream.isEndStreamReceived();
    }

    /**
     * DATA for a stream that is not open. On a stream this endpoint reset (an early response, a refused
     * or overrun stream) the peer may have sent it before it saw the RST_STREAM: ignored (RFC 9113
     * §5.1). On another closed stream it is a stream error STREAM_CLOSED (§6.1). Either way it counts
     * against the connection window, credited back at once: it is not buffered (§6.9). DATA on stream 0 or
     * on a stream never opened stays a connection error (§6.1, §5.1).
     */
    private void discardData(int streamId, int flowLength, int dataLength) throws IOException {
        if (streamId == 0 || isIdle(streamId)) {
            throw new Http2ConnectionException(Http2ErrorCode.PROTOCOL_ERROR, "DATA for idle stream " + streamId);
        }
        consumeConnectionWindow(flowLength);
        if (!resetStreams.contains(streamId)) {
            // A stream forgotten since, or closed without a reset: answered with a frame. A peer
            // that cycles over more closed streams than are remembered gets one for each DATA.
            countControlFrame();
            resetStreams.add(streamId);
            frameWriter.writeRstStream(streamId, Http2ErrorCode.STREAM_CLOSED);
        } else if (dataLength == 0) {
            // a frame with no data on a reset stream, padded or not: ignored, but no window bounds a run of them
            countControlFrame();
        }
        creditConnectionWindow(flowLength);
    }

    /** The flow-controlled size of a DATA frame: its whole payload, padding included (RFC 9113 §6.9.1). */
    private static int flowControlledLength(Http2Frame.DataFrame frame) {
        boolean padded = (frame.flags() & Http2Frame.FLAG_PADDED) != 0;
        return frame.data().remaining() + (padded ? frame.padding() + 1 : 0);
    }

    /**
     * Gives {@code n} bytes back to the connection receive window: request body bytes the application consumed or that
     * were dropped unread, padding, DATA of a stream that is gone. The peer is told once an eighth of the connection window is owed, or
     * as soon as it holds less than a frame of window and 1 KiB is owed (whatever is owed, once it holds none), so a
     * stream whose body nobody reads never leaves the others without the credit they earned. Any thread: a handler
     * reading its body, the connection thread, which calls it with 0 after each DATA frame it counted against the
     * window: what was owed when the window was still wide is due once the frame took it down.
     */
    private void creditConnectionWindow(int n) {
        if (n > 0) connectionWindowOwed.addAndGet(n);
        if (closing) return; // the peer is gone, or going: nothing more is written to it
        int owed = connectionWindowOwed.get();
        if (owed <= 0) return;
        int window = connectionRecvWindow.get();
        boolean due = owed >= connectionWindowUpdateThreshold
                || (window < CONNECTION_WINDOW_LOW && (owed >= CONNECTION_WINDOW_MIN_CREDIT || window <= 0));
        if (!due) return;
        int increment = connectionWindowOwed.getAndSet(0);
        if (increment <= 0) return;
        connectionRecvWindow.addAndGet(increment);
        try {
            frameWriter.writeWindowUpdate(0, increment);
        } catch (IOException _) {
            // connection lost: the frame loop ends with it
        }
    }

    private void handleWindowUpdate(Http2Frame.WindowUpdateFrame frame) throws IOException {
        int increment = frame.windowIncrement();
        int streamId = frame.streamId();
        if (increment == 0) {
            zeroWindowIncrement(streamId);
            return;
        }
        // Counted only when it is of no use: a slow reader opens its window as it reads. A stream waits for a window of
        // MIN_DATA_FRAME (or less: see sendFloor, connectionFloor) on both windows before it sends, so a few bytes of
        // window make no
        // DATA frame of a few bytes but on a window that small (BUG-20261204-03). A connection credit that opens
        // that window for none of the senders that wait for it is counted, and wakes none of them.

        if (streamId == 0) creditConnectionSendWindow(increment);
        else creditStreamSendWindow(streamId, increment);
    }

    /** The peer opened the connection send window by {@code increment}. */
    private void creditConnectionSendWindow(int increment) throws IOException {
        creditConnectionSendWindow(increment, () -> {});
    }

    /**
     * {@link #creditConnectionSendWindow(int)}, running {@code afterCredit} between the credit and the decision whether
     * it served a sender: where a test lets another sender take the window.
     *
     * @return whether the credit served a sender, or none waited; {@code false} counted it as a frame that serves no
     *     request
     */
    boolean creditConnectionSendWindow(int increment, Runnable afterCredit) throws IOException {
        // Check overflow: connection send window must not exceed 2^31-1 (RFC 9113 §6.9.1). Checked
        // and credited at once: a sender giving back a reservation may add to it meanwhile.
        int current;
        do {
            current = connectionSendWindow.get();
            if (current > Integer.MAX_VALUE - increment) {
                throw new Http2ConnectionException(
                        Http2ErrorCode.FLOW_CONTROL_ERROR, "Connection send window overflow");
            }
        } while (!connectionSendWindow.compareAndSet(current, current + increment));
        int opened = current + increment; // what this credit made of the window: a sender may take it before we look
        connectionWindowCredited.addAndGet(increment);
        afterCredit.run();
        boolean served = wakeConnectionWindowWaitersForCredit(opened);
        // Otherwise senders wait for the window and this credit gave none of them what it waits for: a window opened a
        // few bytes at a time (Data Dribble, CVE-2019-9511). It serves no request, and waking them would cost a thread
        // each.
        if (!served) countControlFrame();
        return served;
    }

    /** The peer opened the send window of stream {@code streamId} by {@code increment}. */
    private void creditStreamSendWindow(int streamId, int increment) throws IOException {
        var stream = streams.get(streamId);
        if (stream == null && isIdle(streamId)) {
            // A stream never opened: a connection error PROTOCOL_ERROR (RFC 9113 §5.1, BUG-20261211-01).
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "WINDOW_UPDATE frame on idle stream " + streamId);
        }
        // Check overflow: stream send window must not exceed 2^31-1 (RFC 9113 §6.9.1). Checked
        // and credited at once: a sender giving back a reservation may add to it meanwhile.
        if (stream != null && !stream.creditSendWindow(increment)) {
            resetForPeerError(stream, Http2ErrorCode.FLOW_CONTROL_ERROR);
        }
        // Ignored on a closed stream: the peer may have sent it before it saw the stream end (RFC 9113 §6.9)
    }

    /**
     * A WINDOW_UPDATE with an increment of 0 (RFC 9113 §6.9): on stream 0, the connection's window, a connection error
     * PROTOCOL_ERROR; on a stream, a stream error PROTOCOL_ERROR (see {@link #streamErrorOfPeer}), where it ended the
     * connection (BUG-20261211-11).
     */
    private void zeroWindowIncrement(int streamId) throws IOException {
        if (streamId == 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "WINDOW_UPDATE with zero increment on the connection");
        }
        streamErrorOfPeer(streamId, Http2ErrorCode.PROTOCOL_ERROR, "WINDOW_UPDATE");
    }

    /**
     * A stream error of the peer's {@code frameType} frame on {@code streamId}, not 0 (RFC 9113 §5.4.2): an open stream
     * is reset as for any error of the peer; a closed one gets RST_STREAM, counted as a frame that serves no request;
     * one never opened, on which RST_STREAM may not be sent (§5.1), ends the connection, as §5.4.1 allows.
     */
    private void streamErrorOfPeer(int streamId, Http2ErrorCode error, String frameType) throws IOException {
        var stream = streams.get(streamId);
        if (stream != null) {
            resetForPeerError(stream, error);
        } else if (isIdle(streamId)) {
            throw new Http2ConnectionException(error, frameType + " frame in error on idle stream " + streamId);
        } else {
            countControlFrame();
            resetStreams.add(streamId);
            frameWriter.writeRstStream(streamId, error);
        }
    }

    /**
     * Whether {@code streamId}, not 0, names a stream in the idle state (RFC 9113 §5.1): an even one, which only this
     * endpoint could open and a server opens none, or an odd one past the last the peer opened.
     */
    private boolean isIdle(int streamId) {
        return streamId % 2 == 0 || streamId > lastStreamId;
    }

    /**
     * The peer's RST_STREAM. On stream 0 it is a connection error PROTOCOL_ERROR (RFC 9113 §6.4), on an idle stream
     * too (§5.1): both were ignored (BUG-20261211-01). On a closed stream it is ignored, as the peer may have sent it
     * before it saw the stream end.
     */
    private void handleRstStream(Http2Frame.RstStreamFrame frame) throws Http2ConnectionException {
        int streamId = frame.streamId();
        if (streamId == 0) {
            throw new Http2ConnectionException(Http2ErrorCode.PROTOCOL_ERROR, "RST_STREAM frame on stream 0");
        }
        if (isIdle(streamId)) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "RST_STREAM frame on idle stream " + streamId);
        }
        var stream = streams.remove(streamId);
        if (stream != null) {
            stream.markResetReceived(); // nothing more goes out on it (§5.1)
            stream.cancel();
            wakeConnectionWindowWaiters();
            // A stream still in the map has a handler at work, or about to be: cancelling it is
            // what Rapid Reset repeats (CVE-2023-44487, BUG-20261203-19).
            countPeerReset();
        }
    }

    /**
     * Resets {@code stream} for an error of the peer (a stream error, RFC 9113 §5.4.2), and counts
     * the reset against the peer's budget: a peer can make the server reset streams whose handlers
     * run just as it can reset them itself (MadeYouReset, CVE-2025-8671, BUG-20261203-19).
     * Connection thread only.
     */
    private void resetForPeerError(Http2Stream stream, Http2ErrorCode error) throws IOException {
        resetStream(stream, error);
        countPeerReset();
    }

    /**
     * Takes one reset of a running stream from the peer's budget, a token bucket of
     * {@link #PEER_RESET_BURST} refilled at {@link #PEER_RESETS_PER_SECOND}. A peer past it ends the
     * connection, GOAWAY(ENHANCE_YOUR_CALM) (RFC 9113 §5.4.1, §7): each reset cost the server a
     * handler and the peer nothing. Connection thread only.
     */
    private void countPeerReset() throws Http2ConnectionException {
        if (!peerResets.take()) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many streams reset while their handlers ran");
        }
    }

    /**
     * Takes one frame that serves no request from the peer's budget, a token bucket of
     * {@link #CONTROL_FRAME_BURST} refilled at {@link #CONTROL_FRAMES_PER_SECOND}. A peer past it
     * ends the connection, GOAWAY(ENHANCE_YOUR_CALM) (RFC 9113 §10.5, BUG-20261204-03). Nothing the
     * server sent earlier adds to it: a peer cannot bank tokens with one response and spend them
     * later. Connection thread only.
     */
    private void countControlFrame() throws Http2ConnectionException {
        if (!controlFrames.take()) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many frames that serve no request");
        }
    }

    /**
     * Takes one stream refused while the peer is within its limit from a token bucket of
     * {@link #REFUSED_STREAM_BURST} refilled at {@link #REFUSED_STREAMS_PER_SECOND}. A peer past it
     * ends the connection, GOAWAY(ENHANCE_YOUR_CALM). Connection thread only.
     */
    private void countRefusal() throws Http2ConnectionException {
        if (!refusedStreams.take()) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.ENHANCE_YOUR_CALM, "Too many streams refused while handlers ran on");
        }
    }

    /** Wakes the senders parked on the connection window, so cancelled streams stop waiting. */
    private void wakeConnectionWindowWaiters() {
        connectionSendLock.lock();
        try {
            connectionSendWindowAvailable.signalAll();
        } finally {
            connectionSendLock.unlock();
        }
    }

    /**
     * The peer's GOAWAY (RFC 9113 §6.8). {@code NO_ERROR} is a graceful shutdown: the peer opens no new stream,
     * waits for the ones it opened, then closes the connection; the frame loop goes on, so those streams are
     * served to their end, their DATA, WINDOW_UPDATE and RST_STREAM frames read (BUG-20261209-114). Its last
     * stream id names streams this endpoint opened, and a server opens none. Ending the connection here cancelled
     * the streams in flight, and the peer lost their responses. A peer that never closes is ended by
     * {@code idleTimeout} once its last stream is served. Any other code is a connection error of the peer, which
     * closes the connection after it (§5.4.1): the loop ends, without a GOAWAY of its own. A GOAWAY on a stream
     * is a connection error PROTOCOL_ERROR (§6.8). The first GOAWAY is free; a peer may send more to lower its last
     * stream id, but each one after it, with its debug data, serves no request and counts as a control frame.
     */
    private void handleGoaway(Http2Frame.GoawayFrame frame) throws Http2ConnectionException {
        if (frame.streamId() != 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "GOAWAY frame on non-zero stream " + frame.streamId());
        }
        if (goawayReceived) countControlFrame();
        goawayReceived = true;
        if (frame.errorCode() != Http2ErrorCode.NO_ERROR.code()) peerFailed = true;
    }

    // -------------------------------------------------------------------------
    // Dispatch and response
    // -------------------------------------------------------------------------

    /**
     * Runs the handler with {@link RequestContext#CURRENT} bound; a failure of the application is a 500, logged,
     * be it an exception, a class that does not link, a failed assertion or a recursion too deep (CHAPPE-054).
     */
    private Response invokeHandler(HttpRequestImpl request, Http2Stream stream) {
        try {
            var ctx = new RequestContext(request);
            return ScopedValue.where(RequestContext.CURRENT, ctx).call(() -> handler.handle(request));
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            IOException bodyReadFailure = stream.bodyReadFailure();
            StatusCode clientFailure = clientBodyFailure(e, bodyReadFailure);
            if (clientFailure != null) {
                // The client's failure, not the application's: one line at DEBUG, with no stack trace and no value of
                // the request, where each request of a client that resets its streams logged a WARNING and its stack
                // trace (BUG-20261210-47). The response does not reach a stream reset meanwhile. A read interrupted
                // by the stop of the server is not the application's either: 503, and the same line.
                LOG.log(
                        System.Logger.Level.DEBUG,
                        () -> "The request body of HTTP/2 stream " + stream.streamId() + " could not be read ("
                                + bodyReadFailure.getClass().getName() + "), answered " + clientFailure.code());
                return Response.of(clientFailure);
            }
            // The path escaped and cut, the stack trace at DEBUG, the WARNING lines rationed (BUG-20261213-01).
            HandlerFailureLog.log(LOG, request.method(), request.path(), e);
            return Response.of(StatusCode.INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * The status a handler's {@code failure} is answered with when it is the failed read of the request body,
     * {@code bodyReadFailure}, as is or wrapped: {@code 413} for a body past {@code maxRequestSize}, {@code 400} for
     * a stream reset, by the client or for its error, or a read past {@code readTimeout}, as over HTTP/1.1
     * (BUG-20261209-120). {@code null} for any other failure, the application's: a handler that caught the failed
     * read, then failed for another reason, has a bug of its own. A read interrupted, which is what the server does to
     * its handlers when it stops, is no failure of the client: {@code 503} (BUG-20261210-147). A read past its
     * timeout, a {@link SocketTimeoutException}, is no interrupt.
     */
    static StatusCode clientBodyFailure(Throwable failure, IOException bodyReadFailure) {
        if (!Causes.holds(failure, bodyReadFailure)) return null;
        if (bodyReadFailure instanceof RequestBodyTooLargeException) return StatusCode.PAYLOAD_TOO_LARGE;
        if (bodyReadFailure instanceof InterruptedIOException && !(bodyReadFailure instanceof SocketTimeoutException)) {
            return StatusCode.SERVICE_UNAVAILABLE;
        }
        return StatusCode.BAD_REQUEST;
    }

    // package-private for Http2ResetStreamGuardsTest
    void dispatchStream(Http2Stream stream, boolean hasBody) {
        if (skipCancelled(stream, hasBody)) return;
        Response handled = null;
        boolean completed = false;
        try {
            HttpRequestImpl request = stream.request();

            // HEADERS without END_STREAM: DATA frames carry a body
            if (hasBody) {
                request.setBody(stream.createBody());
            }

            Response response = invokeHandler(request, stream);
            // Released on every exit below (see the finally block), whatever happens to the stream.
            handled = response;

            // A route handed the stream over to a protocol (gRPC): it writes the response itself. A connection
            // takeover has no place here: HTTP/2 removes the Upgrade mechanism (RFC 9113 §8.6), 505.
            if (response instanceof Takeover takeover) {
                if (takeover instanceof Http2Takeover protocol) {
                    if (protocol.streamsRequestBody()) {
                        // A call the route sent to a streaming protocol may stream its request for as long as it
                        // lives (client or bidi streaming), with pauses of any length: readTimeout does not bound it
                        // (ruling F-04). Decided by the route, never by a client header. Only a stream idle both ways
                        // for streamIdleTimeout is cut (BUG-20261210-84). Nor does maxRequestSize: a stream of
                        // messages, each bounded by the protocol (P-1).
                        stream.bodyReadTimeout(null);
                        stream.streamIdleTimeout(config.streamIdleTimeout());
                        stream.exemptFromBodyLimit();
                    }
                    protocol.takeOver(stream, request, this);
                    endIdleStream(stream);
                    endExpiredStream(stream);
                    completed = true;
                    return; // the protocol wrote the head, the data, the trailers and the half-close
                }
                response = takeoverRefusalOf(takeover, request);
            }

            // A request body nobody read is dropped now that the handler answered, not once the response ended,
            // which a slow reader makes wait: BUG-20270102-03.
            if (hasBody) stream.dropRequestBody();

            // The request body went past maxRequestSize before the response started: 413 instead of the
            // handler's response, which is still released in the finally block (CHAPPE-025).
            if (!stream.startResponse()) {
                response = Response.of(StatusCode.PAYLOAD_TOO_LARGE);
            }

            // A head HPACK cannot carry as is (a custom Response bypassing the builder's checks)
            // answers 500 rather than a mangled or malformed field (CHAPPE-008).
            if (!validHeaders(response.headers())) {
                LOG.log(
                        System.Logger.Level.WARNING,
                        "Refusing an invalid response head on stream " + stream.streamId());
                response = Response.of(StatusCode.INTERNAL_SERVER_ERROR);
            }

            sendResponse(stream, response);
            completed = true;
        } catch (IOException | RuntimeException _) {
            // Connection lost, stream reset, or the response body failed mid-stream (a live body the
            // application aborted), or an unexpected failure such as a field the HPACK encoder refused:
            // the stream is reset below.
        } finally {
            // Unless the response completed, whatever ended it (an Error included), reset the stream:
            // otherwise the client would wait forever for an END_STREAM that never comes (RFC 9113
            // §5.4.2), and a reader of its body on another thread for DATA (BUG-20261204-07).
            if (!completed) resetAbortedStream(stream);
            finishStream(stream, hasBody, completed);
            if (handled != null) releaseBody(handled);
        }
    }

    /**
     * What a stream answers instead of {@code takeover}, which is no {@link Http2Takeover}: {@code 505} for a
     * connection takeover (RFC 9113 section 8.6), a protocol's ({@link Http1Takeover}, a WebSocket upgrade) or a
     * generic {@link ConnectionUpgrade}; {@code 500}, logged, for a takeover no protocol of the transport runs.
     */
    private static Response takeoverRefusalOf(Takeover takeover, HttpRequestImpl request) {
        if (takeover instanceof ConnectionUpgrade || takeover instanceof Http1Takeover) {
            return Response.of(StatusCode.HTTP_VERSION_NOT_SUPPORTED);
        }
        TakeoverRefusalLog.unrunnable(LOG, takeover.getClass(), request.path());
        return Response.of(StatusCode.INTERNAL_SERVER_ERROR);
    }

    /**
     * The status the request of a complete initial header list is refused with, {@code null} when
     * the handler may serve it. Past the advertised limit the request holds only part of the list,
     * maybe without its pseudo-headers: never validated, never handed to the handler, 431
     * (CHAPPE-032). A host, {@code :authority} or {@code :scheme} that is none gets 400
     * (BUG-20261205-86), a {@code :method} Chappe does not implement 501 (BUG-20261205-104).
     */
    private static StatusCode refusalOf(HttpRequestImpl request, boolean withinLimit) throws MalformedRequestException {
        if (!withinLimit) return REQUEST_HEADER_FIELDS_TOO_LARGE;
        return extractPseudoHeaders(request);
    }

    /**
     * Answers {@code status} without calling the handler; the body, if any, is never read: 431 to a
     * request whose header list is past the advertised SETTINGS_MAX_HEADER_LIST_SIZE (CHAPPE-032), 400
     * to a request whose host, {@code :authority} or {@code :scheme} is none (BUG-20261205-86), 413
     * to a request whose {@code content-length} is past {@code maxRequestSize} (BUG-20261210-46). The
     * other streams of the connection are untouched.
     */
    private void refuse(Http2Stream stream, boolean hasBody, StatusCode status) {
        if (skipCancelled(stream, hasBody)) return;
        boolean completed = false;
        try {
            // Claims the response as a dispatch does: the body cap then resets a body still growing
            // (CHAPPE-025). The refusal wins over a 413 for a body already past maxRequestSize.
            stream.startResponse();
            sendResponse(stream, Response.of(status));
            completed = true;
        } catch (IOException | RuntimeException _) {
            // the stream is reset below, as for a failed dispatch
        } finally {
            if (!completed) resetAbortedStream(stream);
            finishStream(stream, hasBody, completed);
        }
    }

    /**
     * Ends at once a stream cancelled before its thread ran (reset by either side, or the connection
     * gone): no handler, no response, which nothing could receive (BUG-20261203-19). The thread's
     * place among the running handlers is given back by its caller.
     *
     * @return whether the stream was skipped
     */
    private boolean skipCancelled(Http2Stream stream, boolean hasBody) {
        if (!stream.isCancelled()) return false;
        finishStream(stream, hasBody, false);
        return true;
    }

    /**
     * Ends a stream once its response is out: a request body still arriving is stopped with
     * RST_STREAM(NO_ERROR) (CHAPPE-023), then the stream is closed and dropped.
     */
    private void finishStream(Http2Stream stream, boolean hasBody, boolean completed) {
        if (completed && hasBody) stopUnreadRequestBody(stream);
        stream.close();
        streams.remove(stream.streamId());
    }

    /** Whether every header is a token name with a field value of one-byte chars (CHAPPE-008). */
    private static boolean validHeaders(Headers headers) {
        for (var entry : headers) {
            if (!HeaderFields.isValid(entry.name(), entry.value())) return false;
        }
        return true;
    }

    /**
     * Sends RST_STREAM(INTERNAL_ERROR) for a stream whose response failed, unless it was cancelled, and
     * cancels it: a reader of its request body on another thread (a gRPC worker, the handler's own
     * executor) fails at once. The stream then leaves the stream map, so neither a later reset of the
     * peer nor the end of the connection would reach that reader (BUG-20261204-07).
     */
    private void resetAbortedStream(Http2Stream stream) {
        if (stream.isCancelled()) return; // reset by the peer or connection gone: no frame (§5.4.2)
        resetStreams.add(stream.streamId()); // the request DATA still in flight is ignored (§5.1)
        try {
            writeRstStream(stream, Http2ErrorCode.INTERNAL_ERROR, true);
        } catch (IOException _) {
            // connection lost: nothing more to tell the peer
        }
    }

    /**
     * The response is complete, the request body is not: RFC 9113 §8.1 lets the server ask the client
     * to stop sending it with RST_STREAM(NO_ERROR). The id is remembered first, so the DATA already in
     * flight is ignored instead of failing the whole connection (§5.1) (CHAPPE-023).
     */
    // package-private for Http2StreamResetOnceTest
    void stopUnreadRequestBody(Http2Stream stream) {
        if (stream.isCancelled() || remoteEnded(stream)) return;
        resetStreams.add(stream.streamId());
        streams.remove(stream.streamId());
        try {
            // the cancel fails a reader still waiting for the body instead of letting it wait forever
            writeRstStream(stream, Http2ErrorCode.NO_ERROR, true);
        } catch (IOException _) {
            // connection lost: nothing more to tell the peer
        }
    }

    /**
     * Resets {@code stream} with {@code error} (a stream error, RFC 9113 §5.4.2): remembers its id so
     * the frames the peer already sent on it are ignored, cancels it (its body reader fails, the body it
     * was sending is released, its sender stops waiting), then sends RST_STREAM.
     */
    // package-private for Http2StreamResetOnceTest
    void resetStream(Http2Stream stream, Http2ErrorCode error) throws IOException {
        resetStreams.add(stream.streamId());
        streams.remove(stream.streamId());
        writeRstStream(stream, error, true);
    }

    /**
     * A stream that went idle may not wait for a send window without bound: with no {@code writeTimeout}, the status of
     * its gRPC call, a DATA frame in gRPC-Web, would hold the handler's thread for as long as the client keeps its
     * window closed. The stream is reset with CANCEL instead, and the write fails (BUG-20261210-84). With a {@code
     * writeTimeout}, the wait is bounded as any other.
     */
    private void refuseUnboundedWaitOfIdleStream(Http2Stream stream) throws IOException {
        if (windowWaitNanos != 0 || !stream.idleTimedOut()) return;
        resetStream(stream, Http2ErrorCode.CANCEL);
        throw new IOException("stream " + stream.streamId() + ": idle, and without writeTimeout its last frames"
                + " cannot wait for a send window");
    }

    /**
     * Once a gRPC call cut by {@code streamIdleTimeout} sent its {@code UNAVAILABLE} status, resets its stream with
     * CANCEL, as gRPC servers do: the client stops sending on it, and the server forgets it (BUG-20261210-84).
     */
    private void endIdleStream(Http2Stream stream) {
        if (!stream.idleTimedOut() || stream.isCancelled()) return;
        try {
            resetStream(stream, Http2ErrorCode.CANCEL);
        } catch (IOException _) {
            // the connection is gone: nothing more reaches the client
        }
    }

    /**
     * Ends on the wire the stream of a gRPC call cancelled for its deadline, and keeps its id, so the DATA and trailers
     * its client sent before it saw the end are ignored instead of failing the connection (§5.1, BUG-20261213-09):
     * RST_STREAM(CANCEL) when its status did not go out, RST_STREAM(NO_ERROR) when it did and the request is still
     * open (CHAPPE-023). A stream either side reset is left as it is.
     */
    private void endExpiredStream(Http2Stream stream) {
        if (!stream.isExpired() || stream.isReset()) return;
        boolean ended = stream.isEndStreamSent();
        if (ended && remoteEnded(stream)) return;
        try {
            resetStream(stream, ended ? Http2ErrorCode.NO_ERROR : Http2ErrorCode.CANCEL);
        } catch (IOException _) {
            // the connection is gone: nothing more reaches the client
        }
    }

    /** {@link Body#release() Releases} the body of a response the handler returned; never throws. */
    private static void releaseBody(Response response) {
        try {
            Body body = response.body();
            if (body != null) body.release();
        } catch (RuntimeException _) {
            // best-effort: a release failure must not hide the exchange's outcome
        }
    }

    private void sendResponse(Http2Stream stream, Response response) throws IOException {
        Body body = response.body();
        int status = response.status().code();
        long length = body == null ? 0 : body.contentLength();
        // A response that has no content sends no DATA (RFC 9113 §8.1.1, BUG-20261211-64), and its body is not read, as
        // over HTTP/1.1: a body of unknown length would run its producer for nothing (BUG-20261219-18). The one that
        // ends the exchange (Body.endsTheExchange) is read to its end, discarded, before END_STREAM: a servlet
        // container
        // ties the end of its exchange to it.
        boolean noContent = hasNoContent(stream.request().method(), status);
        boolean hasBody = length != 0 && !(noContent && !(length < 0 && body.endsTheExchange()));

        // A reset (RST_STREAM) or the end of the connection releases the body while it is sent.
        if (body != null) stream.attachResponseBody(body);
        ResponseLength framing = ResponseLength.of(response.headers(), length, status, noContent);
        Headers headers = framing.headers();

        if (hasBody) {
            // HEADERS (without END_STREAM, body follows)
            sendHeaderBlock(stream, () -> hpackEncoder.encode(status, headers), false);
            sendBody(stream, body, noContent ? 0 : framing.limit(), framing.checkEnd());

            // Trailers computed AFTER body consumption (lets streaming impls
            // determine trailers at the end — e.g. grpc-status).
            Headers trailers = response.trailers();
            if (hasTrailers(trailers)) {
                // RFC 9113 §8.1: trailer HEADERS frame with END_STREAM=1
                sendHeaderBlock(stream, () -> hpackEncoder.encodeTrailers(trailers), true);
            } else {
                // Final empty DATA frame with END_STREAM, refused on a reset stream
                frameWriter.writeData(stream, new byte[0], 0, 0, true);
            }

            stream.halfCloseLocal();
        } else {
            // No body: trailers known immediately (default impl does not depend on body)
            Headers trailers = response.trailers();
            if (hasTrailers(trailers)) {
                // Initial HEADERS without END_STREAM, then trailer HEADERS with END_STREAM
                sendHeaderBlock(stream, () -> hpackEncoder.encode(status, headers), false);
                sendHeaderBlock(stream, () -> hpackEncoder.encodeTrailers(trailers), true);
                stream.halfCloseLocal();
            } else {
                // Usual case: a single HEADERS with END_STREAM
                sendHeaderBlock(stream, () -> hpackEncoder.encode(status, headers), true);
            }
        }
    }

    private static boolean hasTrailers(Headers trailers) {
        return trailers != null && !trailers.isEmpty();
    }

    /** Whether the response to {@code method} with {@code status} has no content (RFC 9110 §6.4.1). */
    private static boolean hasNoContent(HttpMethod method, int status) {
        return method == HttpMethod.HEAD || status == 204 || status == 304;
    }

    /**
     * The header fields of a response as they go out, and how much of its body: its {@code content-length} must be the
     * length of its DATA, or the response is malformed (RFC 9113 §8.1.1, BUG-20261211-55). As over HTTP/1.1
     * (BUG-20261211-19), the length of a body of known length wins over a {@code content-length} of the application
     * that is another value or no value; a {@code 204} never carries one, and a response with no content keeps the
     * application's, which names the body a {@code GET} or a {@code 200} would get. A body of unknown length is held
     * to a {@code content-length} of the application that is one number, and one that is not is dropped. Chappe adds
     * none of its own.
     *
     * @param headers  the fields to encode
     * @param limit    the DATA bytes the body may send, {@code -1} for no bound
     * @param checkEnd whether the body must end at {@code limit}: one of unknown length that holds more bytes than its
     *                 {@code content-length} resets the stream
     */
    private record ResponseLength(Headers headers, long limit, boolean checkEnd) {

        static ResponseLength of(Headers headers, long length, int status, boolean noContent) {
            if (!headers.contains(ContentLengths.NAME)) return new ResponseLength(headers, -1, false);
            if (status == 204) return new ResponseLength(withoutContentLength(headers, -1), 0, false);
            if (noContent) return new ResponseLength(headers, -1, false);
            if (length >= 0) {
                Headers sent =
                        ContentLengths.declares(headers, length) ? headers : withoutContentLength(headers, length);
                return new ResponseLength(sent, length, false);
            }
            long declared = ContentLengths.declared(headers);
            return declared < 0
                    ? new ResponseLength(withoutContentLength(headers, -1), -1, false)
                    : new ResponseLength(headers, declared, true);
        }

        /** {@code headers} without {@code content-length}, then with {@code length} as its value unless it is -1. */
        private static Headers withoutContentLength(Headers headers, long length) {
            var builder = Headers.builder();
            for (var entry : headers) {
                if (!entry.name().equalsIgnoreCase(ContentLengths.NAME)) builder.add(entry.name(), entry.value());
            }
            if (length >= 0) builder.add(ContentLengths.NAME, Long.toString(length));
            return builder.build();
        }
    }

    /**
     * Sends the response body as DATA frames without END_STREAM, within the flow-control windows: at most {@code limit}
     * bytes, or every byte for {@code -1}. A body that ends short of {@code limit}, or, when {@code checkEnd}, holds a
     * byte past it, fails with an {@link IOException}, and the stream is reset: its {@code content-length} would not be
     * the length of its DATA (BUG-20261211-55). For a {@code limit} of 0, the body of a response with no content that
     * ends the exchange, it is read to its end and nothing is sent.
     */
    private void sendBody(Http2Stream stream, Body body, long limit, boolean checkEnd) throws IOException {
        // The body is opened once the stream can send its first bytes: a peer that leaves its windows closed holds no
        // descriptor, no deflater and no source, whatever its number of streams (BUG-20270101-106). A file body also
        // takes a permit of the connection, so that a peer that opens its windows a few bytes at a time holds a few
        // descriptors only.
        if (limit != 0) awaitOpenSendWindow(stream, limit);
        // A file opened by the handler holds its permit from its opening: it is counted already (BUG-20270102-06).
        boolean file = body instanceof FileBody fb && fb.heldChannel() == null && limit != 0;
        if (file) acquireFileBodyPermit(stream);
        try (InputStream is = body.asInputStream()) {
            byte[] buf = new byte[DATA_CHUNK_SIZE];
            if (limit == 0) {
                discard(is, buf);
                return;
            }
            long remaining = limit;
            int read;
            while (remaining != 0 && (read = is.read(buf, 0, readSize(buf, remaining))) != -1) {
                writeFlowControlled(stream, buf, 0, read, false);
                if (remaining > 0) remaining -= read;
            }
            if (remaining > 0 || (checkEnd && is.read() != -1)) {
                throw new IOException("stream " + stream.streamId() + ": response body is not its content-length");
            }
        } finally {
            if (file) fileBodyPermits.release();
        }
    }

    /**
     * Waits until both send windows of {@code stream} hold what its first frame needs: the {@code limit} bytes of the
     * body (every byte for {@code -1}), {@link #MIN_DATA_FRAME} at most, as {@link #reserveSendWindow} waits for them.
     * Nothing is reserved: the window may be taken meanwhile, and the first write waits for it again.
     */
    private void awaitOpenSendWindow(Http2Stream stream, long limit) throws IOException {
        int remaining = limit < 0 ? MIN_DATA_FRAME : (int) Math.min(limit, MIN_DATA_FRAME);
        try {
            while (!stream.isCancelled()) {
                if (connectionSendWindow.get() < sendFloor(remaining)) {
                    refuseUnboundedWaitOfIdleStream(stream);
                    if (!awaitConnectionWindow(stream, remaining)) connectionWindowStalled();
                } else if (stream.sendWindow() < sendFloor(remaining)) {
                    refuseUnboundedWaitOfIdleStream(stream);
                    if (!awaitStreamWindow(stream, remaining)) streamStalled(stream);
                } else {
                    return;
                }
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for flow control window");
        }
    }

    /** Waits for one of the {@link #MAX_OPEN_FILE_BODIES} permits of the connection, held while a file body is open. */
    private void acquireFileBodyPermit(Http2Stream stream) throws IOException {
        try {
            fileBodyPermits.acquire();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new IOException("stream " + stream.streamId() + ": interrupted while waiting to open a file");
        }
    }

    /** How much the next read of a body may take into {@code buf}: all of it, or what is left when that is less. */
    private static int readSize(byte[] buf, long remaining) {
        return remaining < 0 ? buf.length : (int) Math.min(buf.length, remaining);
    }

    /** Reads {@code in} to its end, the bytes dropped. */
    private static void discard(InputStream in, byte[] buf) throws IOException {
        int read;
        do {
            read = in.read(buf);
        } while (read != -1);
    }

    /**
     * Writes {@code len} bytes of {@code data} as DATA frames, the last one with {@code endStream},
     * each frame within the send windows it reserved first, waiting for them as needed.
     */
    private void writeFlowControlled(Http2Stream stream, byte[] data, int offset, int len, boolean endStream)
            throws IOException {
        int off = offset;
        int remaining = len;
        try {
            while (remaining > 0) {
                int chunk = reserveSendWindow(stream, remaining, endStream);
                boolean last = chunk == remaining;
                writeReserved(stream, data, off, chunk, last && endStream);
                stream.sent(chunk, last);
                off += chunk;
                remaining -= chunk;
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for flow control window");
        }
    }

    /**
     * Writes {@code len} bytes {@link #reserveSendWindow reserved} on both windows. A write that fails,
     * refused on a reset stream or cut by the transport, gives them back: the peer did not get them, and
     * the other streams may send them (BUG-20261204-06).
     */
    private void writeReserved(Http2Stream stream, byte[] data, int off, int len, boolean endStream)
            throws IOException {
        boolean written = false;
        try {
            frameWriter.writeData(stream, data, off, len, endStream); // refused on a reset stream
            written = true;
        } finally {
            if (!written) {
                stream.returnSendWindow(len);
                returnConnectionWindow(len);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Public SPI for embedded transports (e.g. gRPC in grpc sub-package)
    // -------------------------------------------------------------------------

    /** Shared frame writer — direct access for built-in transports. */
    public Http2FrameWriter frameWriter() {
        return frameWriter;
    }

    /**
     * Encodes and writes the response header block of {@code stream} in one step under the frame
     * writer's lock, so blocks reach the wire in the order the HPACK encoder produced them
     * (CHAPPE-034). Used by the gRPC transports, which send their headers whether or not the stream
     * was cancelled (a gRPC deadline cancels it, then sends {@code DEADLINE_EXCEEDED}), but never on
     * a stream either side reset (RFC 9113 §5.1, BUG-20261203-19): nothing is then encoded nor sent.
     *
     * @throws IOException if the stream was reset, or the write failed (the connection is then closed)
     * @throws IllegalArgumentException if a field cannot be encoded; nothing is then sent
     */
    public void writeResponseHeaders(Http2Stream stream, int status, Headers headers, boolean endStream)
            throws IOException {
        frameWriter.writeHeaderBlock(
                stream.streamId(),
                () -> {
                    refuseIfReset(stream);
                    return ending(stream, hpackEncoder.encode(status, headers), endStream);
                },
                endStream);
    }

    /**
     * {@code block}, once END_STREAM is recorded on {@code stream} when it carries it: called under the write lock
     * once the block is encoded, before it is written (BUG-20261211-06).
     */
    private static byte[] ending(Http2Stream stream, byte[] block, boolean endStream) {
        if (endStream) stream.endStreamSent();
        return block;
    }

    /**
     * Encodes and writes the trailer block of {@code stream}, with END_STREAM, as
     * {@link #writeResponseHeaders} does for the response header block (CHAPPE-034), and as it, never
     * on a stream either side reset.
     *
     * @throws IOException if the stream was reset, or the write failed (the connection is then closed)
     */
    public void writeTrailers(Http2Stream stream, Headers trailers) throws IOException {
        frameWriter.writeHeaderBlock(
                stream.streamId(),
                () -> {
                    refuseIfReset(stream);
                    return ending(stream, hpackEncoder.encodeTrailers(trailers), true);
                },
                true);
    }

    /** Fails a header block for a stream either side reset, under the write lock, before its encoding. */
    private static void refuseIfReset(Http2Stream stream) throws IOException {
        if (stream.isReset()) {
            throw new IOException("stream " + stream.streamId() + " was reset: no HEADERS after RST_STREAM");
        }
    }

    /**
     * Encodes and writes a header block of a response {@code sendResponse} sends, as
     * {@link #writeResponseHeaders} does, unless the stream was reset: no frame for a stream the
     * peer reset (RFC 9113 §5.4.2). The check runs under the write lock, right before the encoding,
     * which would otherwise update the dynamic table for a block never sent.
     *
     * @throws IOException if the stream was reset, or the write failed (the connection is then closed)
     */
    private void sendHeaderBlock(Http2Stream stream, Http2FrameWriter.HeaderBlockEncoder encoder, boolean endStream)
            throws IOException {
        frameWriter.writeHeaderBlock(
                stream.streamId(),
                () -> {
                    if (stream.isCancelled()) {
                        throw new IOException("stream " + stream.streamId() + " reset before its header block");
                    }
                    refuseIfReset(stream); // the peer's RST_STREAM, read before the cancel that follows it
                    return ending(stream, encoder.encode(), endStream);
                },
                endStream);
    }

    /**
     * Sends a payload via one or more DATA frames, respecting H2 flow control.
     * <p>
     * Used by {@code sendResponse} and by {@code io.vidocq.transport.chappe.grpc.internal.GrpcCallImpl}
     * to stream individual messages.
     */
    public void sendDataChunked(Http2Stream stream, byte[] data, int offset, int len, boolean endStream)
            throws IOException {
        // Every DATA frame is refused on a stream either side reset (RFC 9113 §5.1, BUG-20261203-19).
        if (len == 0) {
            frameWriter.writeData(stream, new byte[0], 0, 0, endStream);
            return;
        }
        writeFlowControlled(stream, data, offset, len, endStream);
    }

    // -------------------------------------------------------------------------
    // Flow control helpers
    // -------------------------------------------------------------------------

    /**
     * Waits until the connection window holds {@link #connectionFloor(int) its floor} and the stream window holds
     * {@link #sendFloor(int) its own} of the {@code remaining} bytes to write, then takes from both
     * windows at once what one DATA frame sends: at most {@code remaining}, both windows and the
     * remote max frame size. The caller writes those bytes or gives them back ({@link #writeReserved}).
     * A stream reset by the peer, or the end of the connection, ends the wait with an
     * {@link IOException}.
     *
     * <p>Reserved before the write, never charged after it: concurrent streams that read the
     * connection window in between could otherwise spend the same bytes, past the window, which a
     * client enforcing it answers with GOAWAY(FLOW_CONTROL_ERROR) (BUG-20261204-06). Nothing is held
     * while waiting: a stream whose share of the connection window was taken first gives its stream
     * reservation back and waits for the connection window again.
     *
     * @param endStream whether the write ends the stream: on a stream {@link Http2Stream#expire() cancelled for its
     *     deadline}, only such a write is still sent, and only with the windows open
     * @return the bytes reserved on both windows, at least one
     */
    private int reserveSendWindow(Http2Stream stream, int remaining, boolean endStream)
            throws InterruptedException, IOException {
        while (true) {
            int maxFrame = remoteSettings.maxFrameSize();
            // Only a frame size of 0 or less stops a send with both windows open, which no wait
            // would change. Http2Settings refuses such a size (RFC 9113 §6.5.2); this keeps the
            // loop from spinning if one ever got through (BUG-20261203-15).
            if (maxFrame <= 0) {
                throw new IOException("no DATA frame can be sent: the peer's max frame size is " + maxFrame);
            }
            if (stream.isCancelled()) {
                // A stream cancelled for its deadline still sends the write that ends it, the call's status in
                // gRPC-Web, if the windows hold it now: it never waits for them (BUG-20261213-09).
                int taken = endStream && stream.isExpired() ? reserveOpenSendWindow(stream, remaining, maxFrame) : 0;
                if (taken > 0) return taken;
                throw new IOException("stream " + stream.streamId() + " reset");
            }
            int taken = tryReserveSendWindow(stream, remaining, maxFrame);
            if (taken > 0) return taken;
        }
    }

    /**
     * One attempt of {@link #reserveSendWindow}: waits for a closed window, or reserves on both.
     *
     * @return the bytes reserved, or 0 when it waited, or another stream took the connection window
     */
    private int tryReserveSendWindow(Http2Stream stream, int remaining, int maxFrame)
            throws InterruptedException, IOException {
        // Wait on the connection-level condition if the connection window is closed, else on the stream-level one. Both
        // windows must hold the floor before a frame is written: a connection window opened a few bytes at a time
        // feeds no stream a frame of a few bytes.
        int connectionFloor = connectionFloor(remaining);
        if (connectionSendWindow.get() < connectionFloor) {
            refuseUnboundedWaitOfIdleStream(stream);
            if (!awaitConnectionWindow(stream, remaining)) connectionWindowStalled();
            return 0;
        }
        int streamTaken = stream.reserveSendWindow(sendFloor(remaining), Math.min(remaining, maxFrame));
        if (streamTaken == 0) {
            refuseUnboundedWaitOfIdleStream(stream);
            if (!awaitStreamWindow(stream, remaining)) streamStalled(stream);
            return 0;
        }
        int taken = reserveConnectionWindow(streamTaken, connectionFloor);
        if (taken < streamTaken) stream.returnSendWindow(streamTaken - taken);
        return taken;
    }

    /**
     * {@link #tryReserveSendWindow} without its waits: what both windows hold now, at least {@link #sendFloor the
     * floor} of the stream window; 0 when either is closed.
     */
    private int reserveOpenSendWindow(Http2Stream stream, int remaining, int maxFrame) {
        int connectionFloor = connectionFloor(remaining);
        if (connectionSendWindow.get() < connectionFloor) return 0;
        int streamTaken = stream.reserveSendWindow(sendFloor(remaining), Math.min(remaining, maxFrame));
        if (streamTaken == 0) return 0;
        int taken = reserveConnectionWindow(streamTaken, connectionFloor);
        if (taken < streamTaken) stream.returnSendWindow(streamTaken - taken);
        return taken;
    }

    /**
     * Takes up to {@code max} bytes of the connection send window at once; 0 when it holds less than {@code floor}, the
     * least a frame is worth sending.
     */
    private int reserveConnectionWindow(int max, int floor) {
        while (true) {
            int window = connectionSendWindow.get();
            if (window <= 0 || window < floor) return 0;
            int taken = Math.min(window, max);
            if (connectionSendWindow.compareAndSet(window, window - taken)) return taken;
        }
    }

    /**
     * Gives back {@code n} bytes {@link #reserveConnectionWindow reserved} and not sent, and wakes the
     * senders parked on the connection window. Saturates at 2^31-1: the peer may have credited the
     * window meanwhile, counting bytes it never got as sent.
     */
    private void returnConnectionWindow(int n) {
        if (n <= 0) return;
        connectionSendWindow.accumulateAndGet(n, Http2Stream::saturatedSum);
        wakeConnectionWindowWaiters();
    }

    /**
     * The stream window a stream waits for before it sends what is left of a write: the
     * {@code remaining} bytes, {@link #MIN_DATA_FRAME}, or half the peer's
     * SETTINGS_INITIAL_WINDOW_SIZE (at least one byte), whichever is least (BUG-20261204-03).
     *
     * <p>A window opened a byte at a time, by WINDOW_UPDATE or by a SETTINGS that raises every
     * stream's window, then makes no DATA frame of a byte. Half the initial window, not all of it:
     * a client that credits back what it reads once half its window is consumed (nghttp2, Netty,
     * OkHttp; Go once the credit doubles the peer's window) leaves the server more than half of it
     * whenever it waits for more DATA, so no stream waits on a client waiting on it. A peer that
     * lowers its initial window to shrink the floor also shrinks every window it holds; it makes a
     * stream send under 1 KiB only by opening that stream's own window, one WINDOW_UPDATE per frame.
     */
    private int sendFloor(int remaining) {
        int halfInitialWindow = Math.max(1, remoteSettings.initialWindowSize() / 2);
        return Math.min(remaining, Math.min(MIN_DATA_FRAME, halfInitialWindow));
    }

    /**
     * The connection window a stream waits for before it sends what is left of a write: the {@code remaining} bytes or
     * {@link #MIN_DATA_FRAME}, whichever is less. It does not follow the peer's SETTINGS_INITIAL_WINDOW_SIZE, which
     * governs the windows of the streams and not this one: a peer that lowers it to shrink {@link #sendFloor} opens
     * each stream window once with a single WINDOW_UPDATE, and the DATA frames then follow the connection window alone,
     * which it credits a byte at a time (BUG-20270101-102).
     */
    private static int connectionFloor(int remaining) {
        return Math.min(remaining, MIN_DATA_FRAME);
    }

    /**
     * Waits for the connection send window to open, or the stream to be cancelled, until the
     * connection window has made no progress for {@code writeTimeout} (no bound when it is zero or
     * negative). Progress is {@link Http2Stream#MIN_PROGRESS_BYTES} credited to the connection window by
     * WINDOW_UPDATEs since the last progress, whichever streams then take it: with many streams waiting,
     * each opening serves one of them, and a stream may wait its turn longer than {@code writeTimeout}
     * while the connection keeps moving (BUG-20261203-19). A window opened a few bytes at a time no longer
     * counts as moving: the time senders spent waiting for it adds up, whether one waits or many, until 1 KiB
     * was credited (BUG-20261210-82); a time no sender waits does not count. This bounds the connection, not
     * each stream: the wake-ups of the streams waiting for the window are not fair, so a stream of a
     * connection that moves may lose its turn several times in a row.
     *
     * @return {@code false} when the connection window made no progress for all of it
     */
    private boolean awaitConnectionWindow(Http2Stream stream, int remaining) throws InterruptedException {
        // Whoever cancels the stream, the gRPC deadline watchdog included, wakes this wait.
        stream.onCancel(this::wakeConnectionWindowWaiters);
        int floor = connectionFloor(remaining);
        connectionSendLock.lock();
        try {
            registerConnectionWaiter(floor);
            try {
                long left = windowWaitNanos == 0 ? Long.MAX_VALUE : connectionStallLeft();
                while (true) {
                    if (connectionSendWindow.get() >= floor || stream.isCancelled()) return true;
                    if (left <= 0) return false;
                    if (windowWaitNanos == 0) {
                        connectionSendWindowAvailable.await();
                    } else {
                        // What this wait has left, unless 1 KiB credited meanwhile started a new one for all senders.
                        left = Math.max(connectionSendWindowAvailable.awaitNanos(left), connectionStallLeft());
                    }
                }
            } finally {
                unregisterConnectionWaiter(floor);
            }
        } finally {
            connectionSendLock.unlock();
        }
    }

    /** A sender begins to wait for the connection window with this floor; under {@code connectionSendLock}. */
    private void registerConnectionWaiter(int floor) {
        if (connectionWindowWaiters++ == 0) connectionStallSince = System.nanoTime();
        connectionWaiterFloors.merge(floor, 1, Integer::sum);
    }

    /** A sender ends its wait, registered with this floor; under {@code connectionSendLock}. */
    private void unregisterConnectionWaiter(int floor) {
        connectionWaiterFloors.merge(floor, -1, (n, _) -> n == 1 ? null : n - 1);
        if (--connectionWindowWaiters == 0) connectionStallNanos += System.nanoTime() - connectionStallSince;
    }

    /**
     * Wakes the senders waiting for the connection window after the peer credited it, if the window it made holds what
     * one of them waits for ({@link #connectionFloor}); a credit that opens it for none of them wakes none, so that a window
     * opened a few bytes at a time costs no thread a wake-up (Data Dribble).
     *
     * @param opened the window the credit made, which a sender that was not waiting may have taken meanwhile: it decides,
     *     not the window as it is now
     * @return {@code false} when senders wait and none of them could go on with the window the credit made: it served
     *     no request
     */
    private boolean wakeConnectionWindowWaitersForCredit(int opened) {
        connectionSendLock.lock();
        try {
            if (connectionWaiterFloors.isEmpty()) return true;
            if (opened < connectionWaiterFloors.firstKey()) return false;
            connectionSendWindowAvailable.signalAll();
            return true;
        } finally {
            connectionSendLock.unlock();
        }
    }

    /**
     * How long the senders may still wait for the connection window, under {@code connectionSendLock}: {@code
     * writeTimeout}, less the time some sender waited since the window was last credited {@link
     * Http2Stream#MIN_PROGRESS_BYTES}. Crediting that much starts a new wait.
     */
    private long connectionStallLeft() {
        long now = System.nanoTime();
        long credited = connectionWindowCredited.get();
        if (credited - stallProgressCredited >= Http2Stream.MIN_PROGRESS_BYTES) {
            stallProgressCredited = credited;
            connectionStallNanos = 0;
            connectionStallSince = now;
        }
        return windowWaitNanos - connectionStallNanos - (now - connectionStallSince);
    }

    /**
     * {@link #awaitConnectionWindow} for the send window of {@code stream}, until it holds the
     * {@link #sendFloor floor} of the {@code remaining} bytes, at most {@link #sendStallLeft what the stream
     * has left} (no bound when {@code writeTimeout} is zero or negative). A window opened a byte at a time no
     * longer starts a new wait at each byte (BUG-20261210-82); a reader that keeps reading opens it by the
     * floor long before.
     *
     * @return {@code false} when the stream has waited all it may
     */
    private boolean awaitStreamWindow(Http2Stream stream, int remaining) throws InterruptedException {
        stream.sendLock().lock();
        long start = System.nanoTime();
        try {
            long left = sendStallLeft(stream);
            while (stream.sendWindow() < sendFloor(remaining) && !stream.isCancelled()) {
                if (windowWaitNanos == 0) {
                    stream.sendWindowAvailable().await();
                } else if (left <= 0) {
                    return false;
                } else {
                    left = stream.sendWindowAvailable().awaitNanos(left);
                }
            }
            return true;
        } finally {
            stream.sendWaited(System.nanoTime() - start);
            stream.sendLock().unlock();
        }
    }

    /**
     * How long {@code stream} may still wait for its stream send window: {@code writeTimeout} since it last sent
     * {@link Http2Stream#MIN_PROGRESS_BYTES} or ended a write that never waited, and twice {@code writeTimeout} in all
     * since it last sent {@link Http2Stream#MIN_PROGRESS_BYTES} (BUG-20261210-82, BUG-20261216-20).
     */
    private long sendStallLeft(Http2Stream stream) {
        return stream.sendStallLeft(windowWaitNanos);
    }

    /**
     * The stream waited {@code writeTimeout} for its stream send window without sending {@link
     * Http2Stream#MIN_PROGRESS_BYTES} or ending a write that never waited, or twice {@code writeTimeout} in all without
     * sending {@link Http2Stream#MIN_PROGRESS_BYTES}: the peer left its window closed, or opened it a few bytes at a
     * time, or just enough for every other write, the HTTP/2 twin of a socket that refuses the bytes sent to it. The
     * stream is reset with CANCEL, its response body released, and the response thread freed; the connection and its
     * other streams go on (BUG-20261203-19, BUG-20261210-82, BUG-20261216-20). A reader that keeps reading opens it by
     * more than that well within the timeout, and is never cut.
     */
    private void streamStalled(Http2Stream stream) throws IOException {
        resetStream(stream, Http2ErrorCode.CANCEL);
        throw new IOException("stream " + stream.streamId() + ": the peer let it send less than "
                + Http2Stream.MIN_PROGRESS_BYTES + " bytes in writeTimeout");
    }

    /**
     * The peer left the connection send window closed for {@code writeTimeout}, or credited it less than
     * {@link Http2Stream#MIN_PROGRESS_BYTES} in that time of waiting: nothing can be sent
     * on any stream, as when a flush stalls past it. The connection ends, GOAWAY(ENHANCE_YOUR_CALM),
     * then a lingering close (see {@link #closeAfterGoaway()}, BUG-20261211-13); {@link #close()} cancels
     * every stream (BUG-20261203-19).
     */
    private void connectionWindowStalled() throws IOException {
        if (windowStallClosing.compareAndSet(false, true)) {
            sendGoaway(Http2ErrorCode.ENHANCE_YOUR_CALM);
            // Not on this thread, which a response holds: its body is released as soon as it fails.
            Thread.ofVirtual().name("chappe-h2-goaway-close").start(this::closeAfterGoaway);
        }
        throw new IOException("the peer's connection window stayed closed for writeTimeout");
    }

    // -------------------------------------------------------------------------
    // Pseudo-headers
    // -------------------------------------------------------------------------

    private static final String HOST = "host";
    private static final String CONTENT_LENGTH = "content-length";

    private static final java.util.Set<String> FORBIDDEN_HEADERS =
            java.util.Set.of("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade");

    /**
     * The fields that frame or route the message, which only the header section may carry (RFC 9110 §6.5.1): sent
     * as trailers they are dropped, as over HTTP/1.1 (BUG-20261205-85). With {@link #FORBIDDEN_HEADERS}, which make
     * the trailers malformed instead, they are the fields HTTP/1.1 drops from its trailers (BUG-20261209-117).
     */
    private static final java.util.Set<String> HEADER_SECTION_ONLY =
            java.util.Set.of(CONTENT_LENGTH, HOST, "te", "trailer");

    /**
     * Collects the fields of a trailer section (RFC 9113 §8.1). A pseudo-header, a connection-specific field, or one
     * that is not {@linkplain Http2Fields#isWellFormed well-formed}, makes the message malformed (§8.2.1, §8.2.2,
     * §8.3). The
     * fields of {@link #HEADER_SECTION_ONLY} are dropped. Connection thread only.
     */
    private static final class TrailerSink implements HpackDecoder.HeaderSink {

        private final Headers.Builder fields = Headers.builder();
        private boolean malformed;

        @Override
        public void accept(String name, String value) {
            // A pseudo-header in trailers makes the message malformed (RFC 9113 §8.1, §8.3), a stream error: it used
            // to end the connection (BUG-20261210-32).
            if (name.startsWith(":") || FORBIDDEN_HEADERS.contains(name) || !Http2Fields.isWellFormed(name, value)) {
                malformed = true; // a field of an empty name, or of another name or value: BUG-20261209-118
            } else if (!HEADER_SECTION_ONLY.contains(name)) {
                fields.add(name, value);
            }
        }
    }

    private static final String PSEUDO_METHOD = ":method";
    private static final String PSEUDO_PATH = ":path";
    private static final String PSEUDO_SCHEME = ":scheme";
    private static final String PSEUDO_AUTHORITY = ":authority";

    // Bits of the fields seen while a header list is checked.
    private static final int SEEN_METHOD = 1;
    private static final int SEEN_PATH = 1 << 1;
    private static final int SEEN_SCHEME = 1 << 2;
    private static final int SEEN_AUTHORITY = 1 << 3;
    private static final int SEEN_REGULAR = 1 << 4;

    /**
     * Checks the HTTP/2 pseudo-headers (:method, :path, :scheme, :authority), converts them to
     * request properties, then removes them from the header list. The authority becomes the
     * {@code host} header unless the request carries one (RFC 9113 §8.3.1, CHAPPE-047).
     *
     * @return {@code null} when the request is well-formed: its {@code :method} a token, its
     *         {@code :scheme} a scheme, its {@code :authority} and its single {@code host} field, when
     *         it has them, {@code host[:port]}, its {@code :path} an origin-form or the {@code *} of an
     *         {@code OPTIONS} (BUG-20261205-86), and its method one Chappe implements; otherwise the
     *         status it is answered with on its stream alone, 400 for a host, an authority, a scheme or a
     *         path of no form, 501 for a method of another name or case (BUG-20261205-104)
     * @throws MalformedRequestException for a request RFC 9113 makes malformed, reset on its stream
     */
    private static StatusCode extractPseudoHeaders(HttpRequestImpl request) throws MalformedRequestException {
        // Walk headers: validate ordering, duplicates, forbidden headers (RFC 9113 §8.2.2, §8.3)
        int count = request.headerCount();
        int seen = 0;
        boolean connect = false;
        for (int i = 0; i < count; i++) {
            String name = request.headerName(i);
            if (name == null) continue;
            String value = request.headerValue(i);
            // A field of an empty name, which HPACK can carry, is malformed (RFC 9113 §8.2.1); it used to fail the
            // frame loop, and with it the connection (BUG-20261209-115). So is a field of another name, or of a value
            // that is no field value (BUG-20261209-118). A malformed request is a stream error PROTOCOL_ERROR
            // (§8.1.1): such a field was answered 400 instead (BUG-20261211-03).
            if (name.isEmpty() || !Http2Fields.isWellFormed(name, value)) {
                throw new MalformedRequestException("A field name or value that is not well-formed");
            }
            seen = checkField(name, value, seen);
            connect |= PSEUDO_METHOD.equals(name) && METHOD_CONNECT.equals(value);
        }
        checkRequiredPseudoHeaders(seen, connect);
        return applyPseudoHeaders(request, count);
    }

    private static final String METHOD_CONNECT = "CONNECT";

    /**
     * Checks that the pseudo-headers {@code seen} are the ones the request needs: {@code :method}, {@code :scheme}
     * and {@code :path} (RFC 9113 §8.3.1); for a {@code CONNECT}, {@code :method} and {@code :authority} without
     * {@code :scheme} nor {@code :path} (§8.5). A {@code CONNECT} without {@code :path} was taken for a malformed
     * request, and reset instead of reaching the handler as it does over HTTP/1.1; another request without
     * {@code :scheme} was served (BUG-20261210-45).
     */
    private static void checkRequiredPseudoHeaders(int seen, boolean connect) throws MalformedRequestException {
        if ((seen & SEEN_METHOD) == 0) {
            throw new MalformedRequestException("Missing required :method pseudo-header");
        }
        int required = connect ? SEEN_AUTHORITY : SEEN_SCHEME | SEEN_PATH;
        int forbidden = connect ? SEEN_SCHEME | SEEN_PATH : 0;
        if ((seen & required) != required || (seen & forbidden) != 0) {
            throw new MalformedRequestException(
                    connect
                            ? "CONNECT without :authority, or with :scheme or :path"
                            : "Missing required :scheme or :path pseudo-header");
        }
    }

    /**
     * A request head RFC 9113 makes malformed (§8.1.1): a field name that is not a lowercase token, or a value that
     * is no field value (§8.2.1, BUG-20261211-03), a connection-specific field or a {@code te} other than
     * {@code trailers} (§8.2.2), a pseudo-header unknown, repeated, after a regular field or missing, an empty
     * {@code :path} (§8.3). A stream error PROTOCOL_ERROR, on its stream alone: each used to end the connection and
     * every stream on it (BUG-20261210-32). It never leaves the connection thread, so it carries no stack trace, and
     * its message names no value of the request.
     */
    private static final class MalformedRequestException extends Exception {

        @java.io.Serial
        private static final long serialVersionUID = 1L;

        MalformedRequestException(String message) {
            super(message, null, false, false);
        }
    }

    /** The most digits a {@code content-length} may have: 18 always fit a {@code long}. */
    private static final int CONTENT_LENGTH_MAX_DIGITS = 18;

    /**
     * Records the request's {@code content-length} on {@code stream}, which the DATA frames must then add up to (RFC
     * 9113 §8.1.1, BUG-20261210-34). Its fields must each be one decimal number, all the same: a list ({@code 5, 5}),
     * a sign, another value or two values make the request malformed, as would a length of no DATA frame to carry it.
     * The value reaches the handler as received, so {@code Request.header("content-length")} parses as a number.
     *
     * @return the declared length, -1 when the request declares none
     */
    private static long declareLength(Http2Stream stream) throws MalformedRequestException {
        HttpRequestImpl request = stream.request();
        String declared = null;
        for (int i = 0; i < request.headerCount(); i++) {
            if (!CONTENT_LENGTH.equals(request.headerName(i))) continue;
            String value = request.headerValue(i);
            if (!isDecimal(value) || (declared != null && !declared.equals(value))) {
                throw new MalformedRequestException("content-length is not one decimal value");
            }
            declared = value;
        }
        if (declared == null) return -1;
        long length = Long.parseLong(declared);
        stream.declaredLength(length);
        if (stream.headersEndStream() && !stream.agreesWithDeclaredLength(0, true)) {
            throw new MalformedRequestException("content-length of a request without DATA");
        }
        return length;
    }

    /** Whether {@code value} is 1 to {@value #CONTENT_LENGTH_MAX_DIGITS} ASCII digits, and nothing else. */
    private static boolean isDecimal(String value) {
        if (value.isEmpty() || value.length() > CONTENT_LENGTH_MAX_DIGITS) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * Checks one field of a request header list against the fields {@code seen} before it.
     *
     * @return {@code seen} with the bit of this field
     */
    private static int checkField(String name, String value, int seen) throws MalformedRequestException {
        if (name.charAt(0) != ':') {
            checkRegularField(name, value);
            return seen | SEEN_REGULAR;
        }
        // Pseudo-headers must appear before regular headers (RFC 9113 §8.3)
        if ((seen & SEEN_REGULAR) != 0) {
            throw new MalformedRequestException("Pseudo-header after a regular field");
        }
        int bit = pseudoHeaderBit(name);
        if ((seen & bit) != 0) {
            throw new MalformedRequestException("Duplicate pseudo-header");
        }
        if (bit == SEEN_PATH && (value == null || value.isEmpty())) {
            throw new MalformedRequestException(":path must not be empty");
        }
        return seen | bit;
    }

    private static int pseudoHeaderBit(String name) throws MalformedRequestException {
        return switch (name) {
            case PSEUDO_METHOD -> SEEN_METHOD;
            case PSEUDO_PATH -> SEEN_PATH;
            case PSEUDO_SCHEME -> SEEN_SCHEME;
            case PSEUDO_AUTHORITY -> SEEN_AUTHORITY;
            default -> throw new MalformedRequestException("Unknown pseudo-header");
        };
    }

    private static void checkRegularField(String name, String value) throws MalformedRequestException {
        // Forbidden connection-specific headers (RFC 9113 §8.2.2)
        if (FORBIDDEN_HEADERS.contains(name)) {
            throw new MalformedRequestException("Connection-specific field");
        }
        // TE is only allowed with the value "trailers" (RFC 9113 §8.2.2), a token compared without regard to case
        // (RFC 9110 §10.1.4): Trailers is the same value.
        if ("te".equals(name) && !"trailers".equalsIgnoreCase(value)) {
            throw new MalformedRequestException("te other than trailers");
        }
    }

    /**
     * Applies the checked pseudo-headers to the request and compacts the header list without them.
     * The {@code host} header from {@code :authority} is added once the list is compacted: added
     * before, it fell past the new end of the list and was lost (CHAPPE-047).
     *
     * @return {@code null} when the {@code :method}, the {@code :scheme}, the {@code :authority}, the
     *         {@code host} fields and the {@code :path} are well-formed and the method is one Chappe
     *         implements; 400 when one is malformed: {@code uri()} is built from the host and the path,
     *         and a {@code /}, {@code ?} or {@code #} in the host, or a path of no form, moved its path
     *         away from the one the router matched (BUG-20261205-86); 501 for a method token Chappe does
     *         not implement, matched case-sensitively: {@code get} was served as {@code GET}, and
     *         {@code BREW} failed the whole connection (BUG-20261205-104)
     */
    private static StatusCode applyPseudoHeaders(HttpRequestImpl request, int count) {
        String authority = null;
        String scheme = null;
        String path = null;
        String method = null;
        boolean wellFormed = true;
        int write = 0;
        for (int read = 0; read < count; read++) {
            String name = request.headerName(read);
            if (name == null) continue; // a dropped field: its slot is reclaimed
            String value = request.headerValue(read);
            if (!name.startsWith(":")) {
                request.setHeaderName(write, name);
                request.setHeaderValue(write, value);
                write++;
            } else if (PSEUDO_AUTHORITY.equals(name)) {
                authority = value;
                wellFormed &= HostSyntax.isHost(value);
            } else if (PSEUDO_SCHEME.equals(name)) {
                // Checked, not applied: the scheme of uri() is the connection's.
                scheme = value;
                wellFormed &= HostSyntax.isScheme(value);
            } else if (PSEUDO_PATH.equals(name)) {
                path = value;
                request.setRawUri(value);
            } else { // :method
                method = value;
            }
        }
        // Clear trailing slots
        for (int i = write; i < count; i++) {
            request.setHeaderName(i, null);
            request.setHeaderValue(i, null);
        }
        request.setHeaderCount(write);
        if (path == null) {
            // A CONNECT, the only request without :path: its target is its :authority (RFC 9113 §8.5), as the
            // authority-form is over HTTP/1.1 (BUG-20261210-45).
            path = authority;
            request.setRawUri(authority);
        }

        int hosts = hostFields(request);
        wellFormed &= authorityNotEmpty(request, authority);
        wellFormed &= reconcileHost(request, authority, hosts, scheme);
        return methodAndPathStatus(request, method, path, wellFormed && hosts >= 0 && hosts <= 1);
    }

    private static final String SCHEME_HTTP = "http";
    private static final String SCHEME_HTTPS = "https";

    /**
     * Whether the {@code :authority} and the {@code host} fields of the request are not empty when present (RFC 9113
     * §8.3.1): an empty one names no host, and was served (BUG-20261210-44). The rule holds for a scheme with a
     * mandatory authority; the request is served over the connection's, {@code http} or {@code https}, which
     * {@code uri()} carries, whatever {@code :scheme} declares: an absent or other {@code :scheme} does not lift it.
     */
    private static boolean authorityNotEmpty(HttpRequestImpl request, String authority) {
        if (authority != null && authority.isEmpty()) return false;
        for (int i = 0; i < request.headerCount(); i++) {
            if (HOST.equalsIgnoreCase(request.headerName(i))
                    && request.headerValue(i).isEmpty()) return false;
        }
        return true;
    }

    /**
     * Adds the {@code host} field from {@code authority} when the request carries none (CHAPPE-047), and tells
     * whether its single {@code host} field, when it carries one, names the same authority: one that names another
     * is malformed (RFC 9113 §8.3.1), as the handler would read a Host the request contradicts (BUG-20261209-116).
     */
    private static boolean reconcileHost(HttpRequestImpl request, String authority, int hosts, String scheme) {
        if (authority == null) return true;
        if (hosts == 0) {
            request.addHeader(HOST, authority);
            return true;
        }
        return hosts != 1 || sameAuthority(authority, hostField(request), scheme);
    }

    /**
     * Whether {@code authority} and {@code host} name the same authority: the host is case-insensitive (RFC 3986
     * §3.2.2), and the default port of {@code scheme}, or an empty port, is the same as none (§6.2.3).
     */
    private static boolean sameAuthority(String authority, String host, String scheme) {
        return withoutDefaultPort(authority, scheme).equalsIgnoreCase(withoutDefaultPort(host, scheme));
    }

    /** {@code authority} without the default port of {@code scheme}, nor an empty port. */
    private static String withoutDefaultPort(String authority, String scheme) {
        String defaultPort;
        if (SCHEME_HTTPS.equalsIgnoreCase(scheme)) defaultPort = ":443";
        else if (SCHEME_HTTP.equalsIgnoreCase(scheme)) defaultPort = ":80";
        else defaultPort = null;
        String s = authority;
        if (defaultPort != null && s.endsWith(defaultPort)) s = s.substring(0, s.length() - defaultPort.length());
        return s.endsWith(":") ? s.substring(0, s.length() - 1) : s;
    }

    /** The value of the request's first {@code host} field. */
    private static String hostField(HttpRequestImpl request) {
        for (int i = 0; i < request.headerCount(); i++) {
            if (HOST.equalsIgnoreCase(request.headerName(i))) return request.headerValue(i);
        }
        return "";
    }

    /**
     * Applies {@code method} to the request when Chappe implements it, then tells the status the request is
     * refused with: 400 when {@code fieldsWellFormed} is false, the method is not a token or the path of no form;
     * 501 for a method token Chappe does not implement; {@code null} when it may be served.
     */
    private static StatusCode methodAndPathStatus(
            HttpRequestImpl request, String method, String path, boolean fieldsWellFormed) {
        // A method is a case-sensitive token (RFC 9110 §9.1); HttpMethod.of ignores the case.
        HttpMethod resolved = HttpTokens.method(method);
        if (resolved != null) request.setMethod(resolved);
        // :path is an origin-form, or '*' for OPTIONS, without '#' (RFC 9113 §8.3.1); the target of a CONNECT, its
        // :authority, is host:port (§8.5).
        boolean target = resolved == HttpMethod.CONNECT
                ? RequestTargets.isAuthorityForm(path)
                : RequestTargets.isHttp2Path(path, resolved);
        if (!fieldsWellFormed || !HttpTokens.isToken(method) || !target) {
            return StatusCode.BAD_REQUEST;
        }
        return resolved == null ? StatusCode.NOT_IMPLEMENTED : null;
    }

    /** How many {@code host} fields the request carries; -1 when one of them is not {@code host[:port]}. */
    private static int hostFields(HttpRequestImpl request) {
        int hosts = 0;
        for (int i = 0; i < request.headerCount(); i++) {
            if (!HOST.equalsIgnoreCase(request.headerName(i))) continue;
            if (!HostSyntax.isHost(request.headerValue(i))) return -1;
            hosts++;
        }
        return hosts;
    }

    // -------------------------------------------------------------------------
    // Client preface & GOAWAY
    // -------------------------------------------------------------------------

    private void validateClientPreface() throws IOException {
        // The client preface is 24 bytes: "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
        for (int i = 0; i < CLIENT_PREFACE.length; i++) {
            if (!readBuffer.hasRemaining()) {
                readBuffer.compact();
                int read;
                try {
                    read = readChannel.read(readBuffer);
                } finally {
                    readBuffer.flip(); // a failed read leaves the buffer in read mode (CHAPPE-013)
                }
                if (read == -1) {
                    throw new IOException("Connection closed during client preface");
                }
            }
            byte b = readBuffer.get();
            if (b != CLIENT_PREFACE[i]) {
                throw new Http2ConnectionException(
                        Http2ErrorCode.PROTOCOL_ERROR, "Invalid HTTP/2 client connection preface");
            }
        }
    }

    private void sendGoaway(Http2ErrorCode errorCode) {
        sendGoaway(lastStreamId, errorCode);
    }

    private void sendGoaway(int lastStream, Http2ErrorCode errorCode) {
        try {
            frameWriter.writeGoaway(lastStream, errorCode);
            goawaySent = true;
        } catch (IOException _) {
            // Connection already broken
        }
    }

    // -------------------------------------------------------------------------
    // Close
    // -------------------------------------------------------------------------

    /**
     * Ends the connection at a deadline (BUG-20261203-23), on the deadline thread while the frame loop
     * may be blocked in a read: a GOAWAY first when writes are bounded, then a lingering close (see {@link
     * #closeAfterGoaway()}); the frame loop's close cancels every stream. The GOAWAY is NO_ERROR
     * for an idle connection, and ENHANCE_YOUR_CALM for a peer that stalled mid-frame, as for a peer
     * that keeps the connection window closed. It names the last stream served: no stream is served
     * once a deadline passed, so a client knows every later one, refused or never dispatched, can be
     * retried (RFC 9113 §6.8).
     */
    private void endOnDeadline(Http2Deadlines.Expiry expiry) {
        if (expiry == Http2Deadlines.Expiry.IDLE && stopGoawaySent) {
            // The server stops and its GOAWAY(NO_ERROR) is out, flushed, the last stream ended: no second GOAWAY, and
            // no lingering close, which waited LingeringClose.TIME on a client that keeps its socket open. A peer that
            // may retry nothing has nothing left to read before the end (BUG-20261211-65).
            closeChannels();
            return;
        }
        if (boundedWrites) {
            var error =
                    expiry == Http2Deadlines.Expiry.IDLE ? Http2ErrorCode.NO_ERROR : Http2ErrorCode.ENHANCE_YOUR_CALM;
            sendGoaway(deadlines.lastServedStream(), error);
        }
        closeAfterGoaway();
    }

    /**
     * Ends the connection gracefully, as the server does when it stops (RFC 9113 §6.8, BUG-20261211-65): a {@code
     * GOAWAY(NO_ERROR)} names the last stream served, a stream the peer opens after it is refused, the streams in
     * flight run to their end, and the connection then closes at once, with no second {@code GOAWAY}. Returns at
     * once: the {@code GOAWAY} is written by a thread of its own, or by the connection's once its {@code SETTINGS}
     * went out. {@link #awaitDrained} tells when the connection closed. Idempotent.
     */
    public void shutdownGracefully() {
        if (!shutdownAsked.compareAndSet(false, true)) return;
        if (settingsSent) {
            Thread.ofVirtual().name("chappe-h2-goaway").start(this::drain);
        } else {
            // No stream is served before the preface: nothing to wait for. run() sends the GOAWAY after its SETTINGS.
            drained.countDown();
        }
    }

    /**
     * Waits up to {@code nanos} until the connection closed after {@link #shutdownGracefully}: its streams completed,
     * their last frames flushed.
     *
     * @return whether it did within {@code nanos}
     */
    public boolean awaitDrained(long nanos) throws InterruptedException {
        return drained.await(nanos, TimeUnit.NANOSECONDS);
    }

    /** Stops serving new streams and sends the {@code GOAWAY(NO_ERROR)} that names the last one served, once. */
    private void drain() {
        if (!drainBegun.compareAndSet(false, true)) return;
        int lastServed = deadlines.drain();
        try {
            frameWriter.writeGoaway(lastServed, Http2ErrorCode.NO_ERROR);
            stopGoawaySent = true;
        } catch (IOException _) {
            // Connection already broken: its close ends the drain
        }
        deadlines.endWhenIdle();
    }

    /**
     * Ends the connection from a thread other than the frame loop's, once it sent a GOAWAY, or tried to. The GOAWAY
     * lingers as the one of a connection error does (BUG-20261211-13): closed at once, the frames the peer sent before
     * it read the GOAWAY would reach a closed socket, whose reset may destroy the GOAWAY. The frame loop is left
     * {@link LingeringClose#TIME} to end, on the peer's next frame or the end of its stream: its {@link #close()} then
     * drains what the peer still sends and closes. A frame loop still blocked then, on a peer that sends nothing or
     * stalled mid-frame, is ended by closing the transport. Without a GOAWAY the transport is closed at once.
     */
    private void closeAfterGoaway() {
        if (goawaySent && frameLoopEndsWithin(LingeringClose.TIME)) return;
        closeChannels();
    }

    private boolean frameLoopEndsWithin(Duration time) {
        try {
            return frameLoopEnded.await(time.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void close() {
        closing = true;
        frameLoopEnded.countDown();
        deadlines.stop();
        // Cancel all active streams: their pending reads end, the bodies they were sending are
        // released and their senders stop waiting for window.
        for (var stream : streams.values()) {
            stream.cancel();
        }
        streams.clear();
        wakeConnectionWindowWaiters();
        // Before the channels close: once the peer sees the connection end, its handlers are charged.
        orphanRunningHandlers();
        // The frames of the peer still unread would make the close a reset, which may destroy the GOAWAY before the
        // peer reads it: half-close, drain for a bounded time, then close (BUG-20261211-05, BUG-20261211-13).
        if (goawaySent) LingeringClose.drainBeforeClose(readChannel, readBuffer.clear());
        closeChannels();
        drained.countDown();
    }

    /** Closes the channels, best-effort: close errors are ignored. */
    private void closeChannels() {
        try {
            readChannel.close();
        } catch (IOException _) {
            // ignored : best-effort cleanup
        }
        try {
            writeChannel.close();
        } catch (IOException _) {
            // ignored : best-effort cleanup
        }
    }
}
