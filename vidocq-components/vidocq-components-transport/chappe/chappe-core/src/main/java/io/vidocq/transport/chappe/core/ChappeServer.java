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
package io.vidocq.transport.chappe.core;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import io.vidocq.transport.chappe.api.ChappeException;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.OpenFiles;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.api.internal.HandlerFailureLog;
import io.vidocq.transport.chappe.api.internal.LogText;
import io.vidocq.transport.chappe.http.BoundedReads;
import io.vidocq.transport.chappe.http.ByteBufferPool;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.HttpConnection;
import io.vidocq.transport.chappe.http.SslHandler;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.internal.Http2ServerResources;
import io.vidocq.transport.chappe.http.internal.OrphanedHandlers;

/**
 * Chappe HTTP server implementation — virtual threads, TLS, buffer pooling.
 * <p>
 * Each accepted connection is handled by a dedicated virtual thread.
 * The protocol (HTTP/1.1 or HTTP/2) is detected via ALPN (TLS) or
 * by byte sniffing (cleartext).
 */
final class ChappeServer implements Server {

    private static final System.Logger LOG = System.getLogger(ChappeServer.class.getName());

    private static final int BUFFER_SIZE = 16384;
    private static final int MAX_POOL_SIZE = 1024;

    private final ServerConfig config;
    private final Handler handler;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ByteBufferPool bufferPool = new ByteBufferPool(BUFFER_SIZE, MAX_POOL_SIZE);

    private final AtomicReference<ServerSocketChannel> serverChannel = new AtomicReference<>();
    private final AtomicReference<ExecutorService> executor = new AtomicReference<>();
    private final AtomicReference<Thread> acceptThread = new AtomicReference<>();

    /**
     * Live client sockets currently being handled. Required so {@link #stop()} can
     * force-close them <em>before</em> the executor is shut down, which short-circuits
     * any in-flight {@code channel.write()} via {@link java.nio.channels.ClosedChannelException}.
     *
     * <p>Without this, a virtual thread that was mid-write when {@code stop()} runs
     * could finish its write <em>after</em> the listening port had been freed and
     * recycled by the OS for a sibling {@code Server} instance in the same JVM
     * (typical in test forks). The leftover bytes then surfaced as a fake response
     * on the next test's socket — observed as 401/200/EOF/broken-pipe symptoms in
     * CHAPPE-004.
     */
    private final Set<SocketChannel> activeConnections = ConcurrentHashMap.newKeySet();

    /**
     * The HTTP/2 connections running, which {@link #stop()} ends gracefully before it closes their sockets: a {@code
     * GOAWAY(NO_ERROR)}, then their streams in flight complete within {@code shutdownGracePeriod} (BUG-20261211-65).
     */
    private final Set<Http2Connection> http2Connections = ConcurrentHashMap.newKeySet();

    /**
     * The HTTP/1.x connections running, which {@link #stop()} tells to serve no request after the one in progress, so
     * that none is served while the HTTP/2 streams complete (BUG-20261211-67).
     */
    private final Set<HttpConnection> http1Connections = ConcurrentHashMap.newKeySet();

    /**
     * The HTTP/2 stream handlers still running after their connection ended, by peer, shared by
     * every HTTP/2 connection of this server: a peer cannot escape its handler limit by closing its
     * connection and opening another (BUG-20261204-02). The handlers of the streams run on the server's executor
     * (BUG-20261209-113).
     */
    private final Http2ServerResources http2Resources;

    /**
     * The files the server holds open at once to send them, against {@code maxOpenFiles}: a handler takes a place
     * when it opens a file for its response, and the body gives it back when it ends (BUG-20270102-06).
     */
    private final OpenFiles openFiles;

    /**
     * The connections being handled, against {@code maxConnections} and, per client address, {@code
     * maxConnectionsPerAddress}: a slot is taken for each connection accepted and given back when it ends, or when it
     * is not handed over (BUG-20261210-81, BUG-20261216-21).
     */
    private final ConnectionSlots connectionSlots;

    /**
     * Whether a plain connection that opens with the HTTP/2 preface is served as HTTP/2 (h2c with prior knowledge);
     * {@code false} closes it (BUG-20261221-41).
     */
    private final boolean http2Cleartext;

    ChappeServer(ServerConfig config, Handler handler) {
        this(config, handler, ConnectionSlots.NO_EXEMPTION, true);
    }

    /**
     * @param exemptFromAddressLimit the client addresses {@code maxConnectionsPerAddress} does not apply to
     * @param http2Cleartext whether a plain connection that opens with the HTTP/2 preface is served as HTTP/2
     */
    ChappeServer(
            ServerConfig config,
            Handler handler,
            Predicate<InetAddress> exemptFromAddressLimit,
            boolean http2Cleartext) {
        this.config = config;
        this.handler = handler;
        this.http2Cleartext = http2Cleartext;
        this.openFiles = OpenFiles.limited(config.maxOpenFiles());
        this.http2Resources = new Http2ServerResources(new OrphanedHandlers(), this::executeStream, openFiles);
        this.connectionSlots = new ConnectionSlots(
                config.maxConnections(),
                config.maxConnectionsPerAddress(),
                exemptFromAddressLimit,
                config.connectionShares());
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            throw new ChappeException.ServerException("Server is already running");
        }

        ServerSocketChannel ch;
        try {
            ch = bindWithRetry();
        } catch (IOException e) {
            running.set(false);
            throw new ChappeException.ServerException("Failed to bind to " + config.host() + ":" + config.port(), e);
        }

        serverChannel.set(ch);
        executor.set(Executors.newVirtualThreadPerTaskExecutor());

        // unstarted() then set() then start(): guarantees acceptThread visibility
        // before a concurrent stop() call (otherwise join could be skipped)
        var thread = Thread.ofVirtual().name("chappe-accept").unstarted(this::acceptLoop);
        acceptThread.set(thread);
        thread.start();
    }

    @SuppressWarnings("java:S2095") // we open a socket and then keep it
    private ServerSocketChannel bindWithRetry() throws IOException {
        ServerSocketChannel ch = null;
        IOException lastBindEx = null;
        boolean done = false;
        final boolean wildcard = config.port() == 0 && isWildcardHost(config.host());
        for (int attempt = 0; attempt < 5 && !done; attempt++) {
            try {
                ch = ServerSocketChannel.open();
                // SO_REUSEADDR only: allows rebinding a port still in TIME_WAIT on restart.
                // SO_REUSEPORT is deliberately NOT set — Chappe has a single accept loop per
                // Server, so kernel load-balancing across sockets buys nothing, and it would
                // let two live Server instances in the same JVM share one port and steal each
                // other's connections (cross-server contamination — see CHAPPE-004).
                ch.setOption(java.net.StandardSocketOptions.SO_REUSEADDR, true);
                ch.bind(new InetSocketAddress(config.host(), resolveBindPort(wildcard)), config.backlog());
                ch.configureBlocking(true);
                lastBindEx = null;
                done = true;
            } catch (IOException e) {
                lastBindEx = e;
                closeQuietly(ch);
                if (attempt < 4 && !sleepBeforeRetry(attempt)) {
                    done = true;
                }
            }
        }
        if (lastBindEx != null) {
            throw lastBindEx;
        }
        return ch;
    }

    /**
     * Resolve the port to hand to {@code bind}. For a fixed port this is simply
     * {@code config.port()}. For an ephemeral request ({@code port == 0}) there are two cases.
     *
     * <h4>Specific host (loopback or a concrete interface address)</h4>
     * Returns {@code 0}: the listener binds {@code host:0} directly and the kernel picks and
     * binds the port atomically, so there is no window in which another thread or process can
     * take it (CHAPPE-030). A foreign service cannot hold the same port on the same specific
     * address, so the CHAPPE-004 #3 problem below cannot occur either.
     *
     * <h4>Wildcard host ({@code 0.0.0.0} or {@code ::})</h4>
     * <strong>Never bind port 0 directly on a wildcard.</strong> A plain
     * {@code bind(0.0.0.0, 0)} can return a port a foreign service already owns on
     * {@code 127.0.0.1}/{@code ::1} — a different address family, so the two binds silently
     * coexist — and a loopback client is then sometimes routed to the foreign socket instead of
     * ours. This surfaced as tests receiving responses from an IDE's built-in server or a local
     * DB driver (CHAPPE-004 #3). So we first bind a throwaway socket to {@code 127.0.0.1:0}: the
     * kernel only hands back a port that is free on the loopback address. The probe is closed and
     * the real listener binds that port. Between the probe's close and the real bind another
     * party can take the port (CHAPPE-030); that window stays open for the wildcard and is
     * repaired by the retry loop in {@link #bindWithRetry()}, which probes again at each attempt.
     *
     * @param wildcard whether the configured host is a wildcard address
     */
    private int resolveBindPort(boolean wildcard) throws IOException {
        if (config.port() != 0) {
            return config.port();
        }
        if (!wildcard) {
            return 0;
        }
        try (ServerSocketChannel probe = ServerSocketChannel.open()) {
            // The IPv4 loopback as raw bytes: no name to resolve, whatever the IPv6 preference.
            probe.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0));
            return ((InetSocketAddress) probe.getLocalAddress()).getPort();
        }
    }

    /**
     * Whether {@code host} resolves to a wildcard address. An unresolvable host is reported as
     * not a wildcard: the bind then fails on it exactly as it did before.
     */
    private static boolean isWildcardHost(String host) {
        try {
            return InetAddress.getByName(host).isAnyLocalAddress();
        } catch (IOException _) {
            return false;
        }
    }

    private static void closeQuietly(ServerSocketChannel ch) {
        if (ch == null) return;
        try {
            ch.close();
        } catch (IOException closeEx) {
            LOG.log(
                    System.Logger.Level.DEBUG,
                    () -> "Cleanup serverChannel failed before bind retry: " + closeEx.getMessage());
        }
    }

    private static boolean sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(100L * (attempt + 1));
            return true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Waits for each connection to leave its exchanges, until {@code graceNanos} after {@code startNanos}. */
    private static void awaitEnded(List<HttpConnection> connections, long graceNanos, long startNanos) {
        for (HttpConnection connection : connections) {
            long left = graceNanos - (System.nanoTime() - startNanos);
            if (left <= 0 || !connection.awaitEnded(left)) return;
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        // 1. Close the ServerSocketChannel — unblocks accept() and prevents new
        //    connections from being accepted while we drain the existing ones.
        var ch = serverChannel.getAndSet(null);
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, () -> "Closing serverChannel during stop: " + e.getMessage());
            }
        }

        // 2. Wait for accept thread termination. The interrupt ends a pause between two failed
        //    accept() calls at once (BUG-20261206-112); the closed channel ends a blocked accept().
        var th = acceptThread.getAndSet(null);
        if (th != null) {
            th.interrupt();
            try {
                th.join(5000);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }

        // 3. HTTP/1.x: the request in progress is answered with Connection: close, an idle connection closes now
        //    (BUG-20261211-67). HTTP/2: a GOAWAY(NO_ERROR) to each connection names the last stream it serves; the
        //    streams in flight run to their end, within shutdownGracePeriod, before the sockets are closed
        //    (BUG-20261211-65).
        var draining1 = List.copyOf(http1Connections);
        for (HttpConnection connection : draining1) {
            connection.shutdownGracefully();
        }
        long graceNanos = saturatedNanos(config.shutdownGracePeriod());
        long drainStart = System.nanoTime();
        drainHttp2(config.shutdownGracePeriod());
        // The response in progress on an HTTP/1.x connection is written before its socket is closed, within the
        // same grace period: the handler of that request may finish at the very moment the HTTP/2 streams do.
        awaitEnded(draining1, graceNanos, drainStart);

        // 4. Force-close every live client socket. This is what makes any
        //    in-flight `channel.write()` fail with ClosedChannelException —
        //    interrupt alone (via shutdownNow below) does NOT cancel a blocking
        //    write, only closing the channel does. Without this step, a virtual
        //    thread mid-write could finish *after* the listen port has been
        //    recycled by the OS to a sibling Server in the same JVM, leaking
        //    bytes onto another test's socket (CHAPPE-004).
        for (SocketChannel conn : activeConnections) {
            try {
                conn.close();
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, () -> "Closing active client during stop: " + e.getMessage());
            }
        }
        activeConnections.clear();

        // 5. Graceful shutdown of handler executor: interrupt the (now writable-
        //    failing) virtual threads, then wait for draining during the grace
        //    period — by now every blocked write has thrown.
        var exec = executor.getAndSet(null);
        if (exec != null) {
            exec.shutdownNow();
            try {
                long graceMs = config.shutdownGracePeriod().toMillis();
                //noinspection ResultOfMethodCallIgnored
                exec.awaitTermination(graceMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }

        // 6. Release the buffer pool
        bufferPool.clear();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int port() {
        var ch = serverChannel.get();
        if (ch == null || !ch.isOpen()) return config.port();
        try {
            return ((InetSocketAddress) ch.getLocalAddress()).getPort();
        } catch (IOException _) {
            return config.port();
        }
    }

    @Override
    public InetSocketAddress localAddress() {
        var ch = serverChannel.get();
        if (ch == null || !ch.isOpen()) {
            return new InetSocketAddress(config.host(), config.port());
        }
        try {
            return (InetSocketAddress) ch.getLocalAddress();
        } catch (IOException _) {
            return new InetSocketAddress(config.host(), config.port());
        }
    }

    @Override
    public ServerConfig config() {
        return config;
    }

    // --- Accept loop ---

    /**
     * {@code idleTimeout} as an {@code SO_TIMEOUT}: saturated at {@link Integer#MAX_VALUE} ms, and 0
     * (no bound) for a {@code null}, zero or negative value. A plain {@code int} cast overflowed past
     * about 24.8 days, and {@code setSoTimeout} then threw out of the accept loop (CHAPPE-031).
     */
    static int soTimeoutMillis(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) return 0;
        if (timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) >= 0) return Integer.MAX_VALUE;
        return (int) timeout.toMillis();
    }

    private void acceptLoop() {
        // Capture once — these references do not change during the acceptLoop lifetime
        var ch = serverChannel.get();
        var exec = executor.get();
        if (ch == null || exec == null) return;

        // Thread::sleep as the pause between failed accept() calls: stop() interrupts this thread (BUG-20261206-112)
        new AcceptLoop(
                        ch,
                        soTimeoutMillis(config.idleTimeout()),
                        running::get,
                        (clientChannel, ended) -> dispatch(exec, clientChannel, ended),
                        Thread::sleep,
                        System::nanoTime,
                        LOG)
                .limitedBy(connectionSlots)
                .evictingWith(config.connectionShares().evictIdle() ? this::evictLongestIdle : null)
                .run();
    }

    /**
     * Closes the HTTP/1.1 connection that has waited longest for its next request: the server is at {@code
     * maxConnections}, and a connection that serves nobody gives its slot to one that will. An HTTP/2 connection is
     * not closed, whatever its streams (BUG-20270102-05).
     *
     * @return whether a connection was closed
     */
    boolean evictLongestIdle() {
        HttpConnection longest = null;
        long longestSince = 0;
        for (HttpConnection connection : http1Connections) {
            Long since = connection.idleSinceNanos();
            if (since != null && (longest == null || since - longestSince < 0)) {
                longest = connection;
                longestSince = since;
            }
        }
        return longest != null && longest.closeIfIdle();
    }

    /** The connections the server handles now, counted against {@code maxConnections}. For the tests. */
    int connectionsInUse() {
        return connectionSlots.taken();
    }

    /**
     * Runs the handler of an HTTP/2 stream on the server's executor, as the connections run: {@link #stop()}
     * interrupts it and waits for it up to {@code shutdownGracePeriod} (BUG-20261209-113). Rejected once the
     * server stops, which refuses the stream. Package-private for its test.
     */
    void executeStream(Runnable task) {
        var exec = executor.get();
        if (exec == null) throw new RejectedExecutionException("The server is stopped");
        exec.execute(task);
    }

    /**
     * Registers an accepted connection and submits it to the executor; {@code false} when the server stops. A
     * connection that is not submitted is deregistered and closed (BUG-20261206-111); an unchecked exception or error of the
     * executor is rethrown after that, for {@link AcceptLoop} to log it and go on. {@code ended} gives the
     * connection's slot back once it ends.
     */
    private boolean dispatch(ExecutorService exec, SocketChannel clientChannel, Runnable ended) {
        // Track for stop()-time force-close. Registering BEFORE submitting
        // avoids a race where stop() runs between submit and the handler's
        // own add: the handler removes itself in its finally block.
        activeConnections.add(clientChannel);
        // Race: stop() may have already iterated the live set and is now in
        // the middle of shutdownNow(). Re-check `running`: if stop() has
        // started, drop the freshly accepted client ourselves so its bytes
        // can never reach the OS layer of a sibling Server (CHAPPE-004).
        if (!running.get()) {
            dropAccepted(clientChannel);
            return false;
        }
        try {
            exec.execute(() -> {
                try {
                    handleConnection(clientChannel);
                } finally {
                    // The connection leaves the count however it ended (BUG-20261210-81), its address too.
                    ended.run();
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException _) {
            // Executor was shut down between our `running` check and submit.
            dropAccepted(clientChannel);
            return false;
        } catch (RuntimeException
                | Error e) { // NOSONAR java:S1181 - the channel is dropped, the error goes on to the accept loop
            dropAccepted(clientChannel);
            throw e;
        }
    }

    /** Deregisters and closes an accepted connection that is not handed to a handler thread. */
    private void dropAccepted(SocketChannel clientChannel) {
        activeConnections.remove(clientChannel);
        closeQuietly(clientChannel);
    }

    private void handleConnection(SocketChannel channel) {
        ByteBuffer readBuffer = null;
        ByteBuffer writeBuffer = null;
        // Whether nothing can touch the buffers any more: a request body read on another thread holds
        // the read buffer of its HTTP/1.x connection until it is detached (BUG-20261205-105).
        boolean reusable = false;
        // Whether the connection ran to its end, or was closed on an I/O error. Anything else thrown (an
        // OutOfMemoryError from a direct buffer, an SSLContext that cannot create an engine, a connection
        // that cannot be built) leaves it open: it is closed below (BUG-20261206-111).
        boolean ended = false;
        try {
            readBuffer = bufferPool.acquire();
            writeBuffer = bufferPool.acquire();
            reusable = config.tlsEnabled()
                    ? handleTlsConnection(channel, readBuffer, writeBuffer)
                    : handleCleartextConnection(channel, readBuffer, writeBuffer);
            ended = true;
        } catch (IOException e) {
            // Thrown before an HTTP/1.x connection ran (HttpConnection.run() throws none), or by an
            // HTTP/2 connection, whose buffers only its own thread uses.
            reusable = true;
            ended = true;
            LOG.log(System.Logger.Level.DEBUG, () -> connectionErrorText(e));
            closeQuietly(channel);
        } finally {
            if (!ended) {
                closeQuietly(channel);
            }
            // Deregister BEFORE returning the buffers so stop() never sees a
            // channel that this thread is about to release a buffer for.
            activeConnections.remove(channel);
            if (reusable) {
                bufferPool.release(readBuffer);
                bufferPool.release(writeBuffer);
            }
        }
    }

    private static void closeQuietly(SocketChannel channel) {
        try {
            channel.close();
        } catch (IOException _) {
            // best-effort, connection already lost
        }
    }

    /**
     * The log line of an I/O error that ended a connection. Its message may carry what the client sent (a failed TLS
     * handshake quotes the name it refused): escaped and cut, so that the client cannot write lines of the log.
     */
    static String connectionErrorText(IOException e) {
        return "I/O error on connection, closing: " + LogText.escaped(e.getMessage(), HandlerFailureLog.MESSAGE_MAX);
    }

    /**
     * TLS connection: SSLEngine handshake → ALPN → dispatch.
     */
    private boolean handleTlsConnection(SocketChannel channel, ByteBuffer readBuffer, ByteBuffer writeBuffer)
            throws IOException {
        SSLContext sslContext = config.sslContext();
        SSLEngine engine = sslContext.createSSLEngine();
        engine.setUseClientMode(false);

        // Configure ALPN and client authentication (per listener, decided at the handshake)
        var sslParams = engine.getSSLParameters();
        sslParams.setApplicationProtocols(config.alpnProtocols().toArray(String[]::new));
        switch (config.clientAuth()) {
            case NEED -> sslParams.setNeedClientAuth(true);
            case WANT -> sslParams.setWantClientAuth(true);
            case NONE -> sslParams.setNeedClientAuth(false); // clears "want" too
        }
        engine.setSSLParameters(sslParams);

        // Handshake, bounded as a whole by idleTimeout (CHAPPE-028)
        var sslHandler = new SslHandler(channel, engine, config.writeTimeout());
        sslHandler.doHandshake(config.idleTimeout());

        // Connection metadata, once per connection, after the handshake (CHAPPE-026)
        var connectionInfo = ConnectionInfo.of(channel, sslHandler.tlsInfo());

        // Protocol negotiated via ALPN
        String protocol = sslHandler.getAlpnProtocol();
        boolean isH2 = "h2".equals(protocol);

        if (isH2) {
            // HTTP/2 via ALPN — no pre-read, Http2Connection handles the preface
            readBuffer.clear();
            readBuffer.flip(); // empty
            runHttp2(new Http2Connection(
                    sslHandler, sslHandler, connectionInfo, handler, config, readBuffer, http2Resources));
            return true;
        }
        // HTTP/1.1 — no pre-read: the connection waits for the first request itself, bounded
        // by idleTimeout like every next one (BUG-20261203-24). Bytes that came with the
        // handshake's last flight stay in the SslHandler, which unwraps them first.
        readBuffer.clear();
        readBuffer.flip(); // empty
        return runHttp1(HttpConnection.Channels.of(sslHandler), connectionInfo, readBuffer, writeBuffer);
    }

    /** Runs an HTTP/2 connection to its end, known to {@link #stop()} meanwhile. */
    private void runHttp2(Http2Connection connection) {
        http2Connections.add(connection);
        try {
            // A connection that starts while the server stops gets its GOAWAY all the same.
            if (!running.get()) connection.shutdownGracefully();
            connection.run();
        } finally {
            http2Connections.remove(connection);
        }
    }

    /**
     * Ends each running HTTP/2 connection gracefully (RFC 9113 §6.8): its {@code GOAWAY(NO_ERROR)} names the last
     * stream it serves, a stream opened after it is refused, and the streams in flight complete. Waits until none
     * serves a stream any more, or {@code grace} passed; the sockets are closed after it. A connection with no stream
     * in flight costs no wait (BUG-20261211-65).
     */
    private void drainHttp2(Duration grace) {
        var draining = List.copyOf(http2Connections);
        for (Http2Connection connection : draining) {
            connection.shutdownGracefully();
        }
        long graceNanos = saturatedNanos(grace);
        long start = System.nanoTime();
        var remaining = draining.iterator();
        boolean inTime = true;
        while (inTime && remaining.hasNext()) {
            long left = graceNanos - (System.nanoTime() - start);
            inTime = left > 0 && awaitDrained(remaining.next(), left);
        }
    }

    /** Whether {@code connection} serves no stream any more within {@code nanos}; {@code false} once interrupted. */
    private static boolean awaitDrained(Http2Connection connection, long nanos) {
        try {
            return connection.awaitDrained(nanos);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** {@code duration} in nanoseconds, saturated; 0 for {@code null}, zero or negative. */
    private static long saturatedNanos(Duration duration) {
        if (duration == null || duration.isNegative()) return 0;
        try {
            return duration.toNanos();
        } catch (ArithmeticException _) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Runs an HTTP/1.x connection to its end.
     *
     * @return whether its buffers may serve another connection ({@link HttpConnection#buffersReusable()})
     */
    private boolean runHttp1(
            HttpConnection.Channels channels,
            ConnectionInfo connectionInfo,
            ByteBuffer readBuffer,
            ByteBuffer writeBuffer) {
        var connection =
                new HttpConnection(channels, connectionInfo, handler, config, readBuffer, writeBuffer, openFiles);
        http1Connections.add(connection);
        try {
            // Told after it was added: a stop that began meanwhile sees it, or it sees the stop.
            if (!running.get()) connection.shutdownGracefully();
            connection.run();
        } finally {
            http1Connections.remove(connection);
        }
        return connection.buffersReusable();
    }

    /**
     * Cleartext connection: byte sniffing → dispatch.
     *
     * @return whether the buffers may serve another connection
     */
    private boolean handleCleartextConnection(SocketChannel channel, ByteBuffer readBuffer, ByteBuffer writeBuffer)
            throws IOException {
        readBuffer.clear();
        // The whole sniff, every read of it, is bounded by one idle timeout from here: SO_TIMEOUT is a
        // silent no-op on blocking SocketChannel reads, so a connect-only client (slowloris) would
        // otherwise hold the connection forever, and a bound per read let a client sending the probe a
        // byte at a time hold it for six of them (BUG-20261210-85).
        long sniffStart = System.nanoTime();
        int read = BoundedReads.readWithTimeout(channel, channel, readBuffer, config.idleTimeout());
        if (read == -1) {
            channel.close();
            return true;
        }
        // Protocol sniffing needs the first 6 bytes ("PRI * ") to recognise the
        // HTTP/2 cleartext connection preface. A single read() is NOT guaranteed
        // to deliver them: TCP may split the 24-byte preface across segments,
        // especially under load. Keep reading while the bytes so far are still a
        // viable preface prefix and we have fewer than 6 of them. Bail out early
        // (route to HTTP/1.1) the moment a byte diverges from the preface — so a
        // real HTTP/1.1 request pays no extra latency. Each read gets what is left
        // of the idle timeout; EOF ends it too. Without this loop a fragmented
        // preface was misrouted to the HTTP/1.1 parser, which then choked on the
        // binary SETTINGS frame and closed mid-handshake (client saw EOF) —
        // CHAPPE-004.
        boolean open = true;
        while (open && readBuffer.position() < H2_PREFACE_PROBE.length && matchesPrefacePrefix(readBuffer)) {
            Duration left = sniffTimeLeft(config.idleTimeout(), System.nanoTime() - sniffStart);
            if (left.isZero()) {
                throw new SocketTimeoutException("the protocol sniff took longer than idleTimeout");
            }
            open = BoundedReads.readWithTimeout(channel, channel, readBuffer, left) != -1;
        }
        readBuffer.flip();

        if (isHttp2Preface(readBuffer)) {
            if (!http2Cleartext) {
                // HTTP/2 over plain HTTP is off: no frame of it is read, and the HTTP/1.1 parser is not handed a
                // preface it would answer with a version error (BUG-20261221-41).
                LOG.log(
                        System.Logger.Level.DEBUG,
                        "Closing a plain connection that opened with the HTTP/2 preface: HTTP/2 over plain HTTP is off");
                channel.close();
                return true;
            }
            runHttp2(new Http2Connection(
                    channel, channel, ConnectionInfo.of(channel, null), handler, config, readBuffer, http2Resources));
            return true;
        }
        return runHttp1(HttpConnection.Channels.of(channel), ConnectionInfo.of(channel, null), readBuffer, writeBuffer);
    }

    /**
     * What is left of {@code idleTimeout} once {@code elapsedNanos} have passed; {@link Duration#ZERO} when nothing
     * is, or when {@code idleTimeout} is {@code null}, zero or negative (the first read of such a connection is cut at
     * once already). Package-private for its test.
     */
    static Duration sniffTimeLeft(Duration idleTimeout, long elapsedNanos) {
        if (idleTimeout == null || idleTimeout.isZero() || idleTimeout.isNegative()) return Duration.ZERO;
        Duration left = idleTimeout.minusNanos(elapsedNanos);
        return left.isNegative() ? Duration.ZERO : left;
    }

    /** The 6 bytes that uniquely identify the start of the HTTP/2 connection preface. */
    private static final byte[] H2_PREFACE_PROBE = {'P', 'R', 'I', ' ', '*', ' '};

    /** True while every byte read so far is still consistent with the HTTP/2 preface prefix. */
    private static boolean matchesPrefacePrefix(ByteBuffer buf) {
        int n = Math.min(buf.position(), H2_PREFACE_PROBE.length);
        for (int i = 0; i < n; i++) {
            if (buf.get(i) != H2_PREFACE_PROBE[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHttp2Preface(ByteBuffer buf) {
        return buf.remaining() >= 6
                && buf.get(0) == 'P'
                && buf.get(1) == 'R'
                && buf.get(2) == 'I'
                && buf.get(3) == ' '
                && buf.get(4) == '*'
                && buf.get(5) == ' ';
    }
}
