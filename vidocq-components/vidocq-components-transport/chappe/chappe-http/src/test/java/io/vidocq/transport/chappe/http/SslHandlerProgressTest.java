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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.security.Principal;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLEngineResult.Status;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every loop of {@link SslHandler} makes progress or ends, whatever the engine answers
 * (BUG-20261203-17). A scripted {@link SSLEngine} gives the answers a real one gives only in rare
 * states: a wrap that does nothing, a buffer the session enlarges, a buffer it does not.
 */
class SslHandlerProgressTest {

    /** The initial sizes of the scripted session: small, so a test fills a buffer with a few bytes. */
    private static final int SIZE = 64;

    private static final Duration PROMPTLY = Duration.ofSeconds(5);

    private ServerSocketChannel listener;
    private Socket client;
    private SocketChannel serverChannel;
    private ScriptedEngine engine;
    private SslHandler ssl;

    @BeforeEach
    void connect() throws IOException {
        listener = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        client = new Socket();
        client.connect(listener.getLocalAddress());
        client.setSoTimeout((int) PROMPTLY.toMillis());
        serverChannel = listener.accept();
        engine = new ScriptedEngine();
        ssl = new SslHandler(serverChannel, engine, Duration.ofSeconds(1));
    }

    @AfterEach
    void disconnect() throws IOException {
        // closing the server channel ends a loop still running
        serverChannel.close();
        client.close();
        listener.close();
    }

    // -------------------------------------------------------------------------
    // Writes that make no progress
    // -------------------------------------------------------------------------

    @Test
    void aWriteTheEngineNeverAdvancesFails() {
        engine.wrap = (_, _) -> result(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 0);
        var failure = assertThrows(SSLException.class, () -> ssl.write(ByteBuffer.allocate(10)));
        assertTrue(failure.getMessage().contains("no progress"), failure.getMessage());
    }

    @Test
    void aWrapUnderflowFailsTheWrite() {
        engine.wrap = (_, _) -> result(Status.BUFFER_UNDERFLOW, HandshakeStatus.NOT_HANDSHAKING, 0, 0);
        assertThrows(IOException.class, () -> ssl.write(ByteBuffer.allocate(10)));
    }

    @Test
    void aWriteRetriesAfterTheEngineReportsTheEndOfAHandshake() throws IOException {
        var reported = new AtomicBoolean();
        engine.wrap = (src, dst) ->
                reported.getAndSet(true) ? copy(src, dst) : result(Status.OK, HandshakeStatus.FINISHED, 0, 0);
        assertEquals(10, ssl.write(ByteBuffer.allocate(10)));
        assertArrayEquals(new byte[10], client.getInputStream().readNBytes(10));
    }

    @Test
    void aWriterWaitingForADelegatedTaskStopsOnceTheSocketIsClosed() throws Exception {
        engine.wrap = (_, _) -> result(Status.OK, HandshakeStatus.NEED_TASK, 0, 0);
        var write = CompletableFuture.supplyAsync(this::writeTen, Thread::startVirtualThread);
        assertThrows(TimeoutException.class, () -> write.get(100, TimeUnit.MILLISECONDS), "the writer waits");
        ssl.abort();
        assertInstanceOf(ClosedChannelException.class, failureOf(write));
    }

    /**
     * The lingering close of an HTTP/2 connection over TLS, after its GOAWAY, does not wait for a writer stalled with
     * the write lock: it skips its close_notify and its drain, as {@link SslHandler#close()} skips its close_notify,
     * and the close follows. It waited for the lock without bound.
     */
    @Test
    void aLingeringCloseDoesNotWaitForAStalledWriter() throws Exception {
        engine.wrap = (_, _) -> result(Status.OK, HandshakeStatus.NEED_TASK, 0, 0);
        var write = CompletableFuture.supplyAsync(this::writeTen, Thread::startVirtualThread);
        assertThrows(TimeoutException.class, () -> write.get(100, TimeUnit.MILLISECONDS), "the writer waits");

        var linger = CompletableFuture.runAsync(
                () -> io.vidocq.transport.chappe.http.internal.LingeringClose.drainBeforeClose(
                        ssl, ByteBuffer.allocate(SIZE)),
                Thread::startVirtualThread);
        try {
            assertDoesNotThrow(
                    () -> linger.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS), "the linger skips, at once");
        } finally {
            ssl.abort();
        }
        assertInstanceOf(ClosedChannelException.class, failureOf(write));
    }

    @Test
    void anInterruptedWriterWaitingForADelegatedTaskStops() throws Exception {
        engine.wrap = (_, _) -> result(Status.OK, HandshakeStatus.NEED_TASK, 0, 0);
        var interruptedAfter = new AtomicBoolean();
        var writer = new CompletableFuture<Throwable>();
        Thread thread = Thread.startVirtualThread(() -> {
            try {
                ssl.write(ByteBuffer.allocate(10));
                writer.complete(null);
            } catch (Throwable e) {
                interruptedAfter.set(Thread.currentThread().isInterrupted());
                writer.complete(e);
            }
        });
        assertThrows(TimeoutException.class, () -> writer.get(100, TimeUnit.MILLISECONDS), "the writer waits");
        thread.interrupt();
        Throwable failure;
        try {
            failure = writer.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError(
                    "an interrupted writer must stop waiting for the task; it is " + thread.getState(), e);
        }
        assertInstanceOf(InterruptedIOException.class, failure);
        assertTrue(interruptedAfter.get(), "the interrupt status must be kept");
    }

    // -------------------------------------------------------------------------
    // Buffers that follow the session's sizes
    // -------------------------------------------------------------------------

    @Test
    void aWrapOverflowEnlargesTheNetworkBuffer() throws IOException {
        engine.session.packetSize = 2 * SIZE;
        engine.wrap = (src, dst) -> dst.remaining() < engine.session.packetSize
                ? result(Status.BUFFER_OVERFLOW, HandshakeStatus.NOT_HANDSHAKING, 0, 0)
                : copy(src, dst);
        assertEquals(100, ssl.write(ByteBuffer.allocate(100)), "one record of 100 bytes, past the first buffer");
        assertEquals(100, client.getInputStream().readNBytes(100).length);
    }

    @Test
    void aWrapOverflowTheSessionDoesNotExplainFails() {
        engine.wrap = (_, _) -> result(Status.BUFFER_OVERFLOW, HandshakeStatus.NOT_HANDSHAKING, 0, 0);
        var failure = assertThrows(SSLException.class, () -> ssl.write(ByteBuffer.allocate(10)));
        assertTrue(failure.getMessage().contains("network buffer"), failure.getMessage());
    }

    @Test
    void anUnwrapOverflowEnlargesTheApplicationBuffer() throws IOException {
        engine.session.applicationSize = 2 * SIZE;
        engine.unwrap = (_, dst) -> {
            if (dst.remaining() < engine.session.applicationSize) {
                return result(Status.BUFFER_OVERFLOW, HandshakeStatus.NOT_HANDSHAKING, 0, 0);
            }
            dst.put(new byte[100]);
            return result(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 100);
        };
        assertEquals(100, ssl.read(ByteBuffer.allocate(200)), "one record of 100 bytes, past the first buffer");
    }

    @Test
    void anUnwrapOverflowTheSessionDoesNotExplainFails() {
        engine.unwrap = (_, _) -> result(Status.BUFFER_OVERFLOW, HandshakeStatus.NOT_HANDSHAKING, 0, 0);
        var failure = assertThrows(SSLException.class, () -> ssl.read(ByteBuffer.allocate(200)));
        assertTrue(failure.getMessage().contains("application buffer"), failure.getMessage());
    }

    @Test
    void aRecordLongerThanTheBufferTheSessionDoesNotEnlargeFails() throws Exception {
        engine.unwrap = (_, _) -> result(Status.BUFFER_UNDERFLOW, HandshakeStatus.NOT_HANDSHAKING, 0, 0);
        client.getOutputStream().write(new byte[SIZE]);
        client.getOutputStream().flush();
        var read = CompletableFuture.supplyAsync(this::readSome, Thread::startVirtualThread);
        var failure = failureOf(read);
        assertInstanceOf(SSLException.class, failure);
        assertTrue(failure.getMessage().contains("network buffer"), failure.getMessage());
    }

    // -------------------------------------------------------------------------
    // Handshake messages that make no progress
    // -------------------------------------------------------------------------

    @Test
    void aHandshakeWrapThatProducesNothingFails() {
        engine.handshakeStatus = HandshakeStatus.NEED_WRAP;
        engine.wrap = (_, _) -> result(Status.OK, HandshakeStatus.NEED_WRAP, 0, 0);
        var failure = assertThrows(SSLException.class, ssl::doHandshake);
        assertTrue(failure.getMessage().contains("produces nothing"), failure.getMessage());
    }

    @Test
    void aPostHandshakeWrapThatProducesNothingFails() {
        engine.unwrap = (_, _) -> result(Status.OK, HandshakeStatus.NEED_WRAP, 0, 0);
        engine.wrap = (_, _) -> result(Status.OK, HandshakeStatus.NEED_WRAP, 0, 0);
        var failure = assertThrows(SSLException.class, () -> ssl.read(ByteBuffer.allocate(10)));
        assertTrue(failure.getMessage().contains("produces nothing"), failure.getMessage());
    }

    // -------------------------------------------------------------------------
    // Writes the engine makes on its own, to a peer that does not read (BUG-20261210-91)
    // -------------------------------------------------------------------------

    /**
     * A TLS 1.3 client that floods KeyUpdate requests and never reads: each one makes the engine wrap an answer, which
     * the reading thread writes. Once the socket's send buffer is full, that write is cut by the write timeout (1 s
     * here) instead of holding the reading thread, and the write lock, for ever.
     */
    @Test
    void aPostHandshakeWriteToAPeerThatDoesNotReadIsBounded() throws Exception {
        serverChannel.setOption(java.net.StandardSocketOptions.SO_SNDBUF, 4 * 1024);
        engine.unwrap = (_, _) -> result(Status.OK, HandshakeStatus.NEED_WRAP, 0, 0);
        engine.handshakeStatus = HandshakeStatus.NEED_WRAP;
        engine.wrap = (_, dst) -> wrapLargeHandshakeRecord(dst);

        var read = CompletableFuture.supplyAsync(this::readSome, Thread::startVirtualThread);

        assertInstanceOf(IOException.class, failureOf(read));
    }

    // -------------------------------------------------------------------------
    // Post-handshake messages a peer sends in a loop
    // -------------------------------------------------------------------------

    /**
     * A peer that sends TLS 1.3 KeyUpdate requests one after the other makes the engine derive keys and wrap an
     * answer for each. The connection answers the first {@link SslHandler#KEY_UPDATE_BURST}, then ends: the read
     * fails, the engine's outbound side is closed, and no further answer is wrapped.
     */
    @Test
    void aPeerThatFloodsKeyUpdatesIsDisconnected() {
        var wraps = new java.util.concurrent.atomic.AtomicInteger();
        scriptKeyUpdates(wraps);

        var failure = assertThrows(SSLException.class, () -> ssl.read(ByteBuffer.allocate(10)));

        assertTrue(failure.getMessage().contains("KeyUpdate"), failure.getMessage());
        assertEquals(SslHandler.KEY_UPDATE_BURST, wraps.get(), "answers written before the connection ends");
        assertTrue(engine.isOutboundDone(), "a writer gets CLOSED, not NEED_TASK for ever");
    }

    /** A few KeyUpdates are not abuse: the peer that stays within the allowance is never cut. */
    @Test
    void aPeerThatStaysWithinTheKeyUpdateAllowanceIsNotDisconnected() throws IOException {
        var wraps = new java.util.concurrent.atomic.AtomicInteger();
        scriptKeyUpdates(wraps);
        var updates = new java.util.concurrent.atomic.AtomicInteger();
        var plainUnwrap = engine.unwrap;
        engine.unwrap = (src, dst) -> {
            if (updates.incrementAndGet() > SslHandler.KEY_UPDATE_BURST) {
                dst.put((byte) 1);
                return result(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 1);
            }
            return plainUnwrap.apply(src, dst);
        };

        assertEquals(1, ssl.read(ByteBuffer.allocate(10)));
        assertEquals(SslHandler.KEY_UPDATE_BURST, wraps.get());
        assertFalse(engine.isOutboundDone());
    }

    /** Each unwrap is a KeyUpdate whose answer the engine wraps: one small record, then back to no handshake. */
    private void scriptKeyUpdates(java.util.concurrent.atomic.AtomicInteger wraps) {
        engine.unwrap = (_, _) -> {
            engine.handshakeStatus = HandshakeStatus.NEED_WRAP;
            return result(Status.OK, HandshakeStatus.NEED_WRAP, 0, 0);
        };
        engine.wrap = (_, dst) -> {
            wraps.incrementAndGet();
            dst.put((byte) 0);
            engine.handshakeStatus = HandshakeStatus.NOT_HANDSHAKING;
            return result(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 1);
        };
    }

    /** The handshake's own flight to a client that does not read is bounded too, with or without a deadline. */
    @Test
    void aHandshakeWriteToAPeerThatDoesNotReadIsBounded() throws Exception {
        serverChannel.setOption(java.net.StandardSocketOptions.SO_SNDBUF, 4 * 1024);
        engine.handshakeStatus = HandshakeStatus.NEED_WRAP;
        engine.wrap = (_, dst) -> wrapLargeHandshakeRecord(dst);

        var handshake = CompletableFuture.supplyAsync(
                () -> {
                    try {
                        ssl.doHandshake();
                        return true;
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                },
                Thread::startVirtualThread);

        assertInstanceOf(IOException.class, failureOf(handshake));
    }

    /** A handshake record of 64 KiB that asks for another wrap: the engine of a peer that keeps asking. */
    private SSLEngineResult wrapLargeHandshakeRecord(ByteBuffer dst) {
        int recordSize = 64 * 1024;
        engine.session.packetSize = recordSize;
        if (dst.remaining() < recordSize) return result(Status.BUFFER_OVERFLOW, HandshakeStatus.NEED_WRAP, 0, 0);
        dst.put(new byte[recordSize]);
        return result(Status.OK, HandshakeStatus.NEED_WRAP, 0, recordSize);
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    private int writeTen() {
        try {
            return ssl.write(ByteBuffer.allocate(10));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private int readSome() {
        try {
            return ssl.read(ByteBuffer.allocate(200));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The {@link IOException} a step running aside ended with; fails if it does not end promptly. */
    private static Throwable failureOf(CompletableFuture<?> step) throws InterruptedException {
        try {
            step.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS);
            throw new AssertionError("the step must fail");
        } catch (TimeoutException e) {
            throw new AssertionError("the step must end, not loop", e);
        } catch (ExecutionException e) {
            return e.getCause() instanceof java.io.UncheckedIOException unchecked ? unchecked.getCause() : e.getCause();
        }
    }

    private static SSLEngineResult result(Status status, HandshakeStatus handshake, int consumed, int produced) {
        return new SSLEngineResult(status, handshake, consumed, produced);
    }

    /** A wrap that copies what fits: the identity "cipher". */
    private static SSLEngineResult copy(ByteBuffer src, ByteBuffer dst) {
        int n = Math.min(src.remaining(), dst.remaining());
        ByteBuffer slice = src.slice(src.position(), n);
        dst.put(slice);
        src.position(src.position() + n);
        return result(Status.OK, HandshakeStatus.NOT_HANDSHAKING, n, n);
    }

    /** One scripted answer of the engine. */
    @FunctionalInterface
    private interface Step {
        SSLEngineResult apply(ByteBuffer src, ByteBuffer dst) throws SSLException;
    }

    /** An engine whose wraps and unwraps are scripted by each test, over a session of settable sizes. */
    private static final class ScriptedEngine extends SSLEngine {

        Step wrap = (_, _) -> {
            throw new SSLException("no wrap expected");
        };
        Step unwrap = (_, _) -> {
            throw new SSLException("no unwrap expected");
        };
        HandshakeStatus handshakeStatus = HandshakeStatus.NOT_HANDSHAKING;
        final ScriptedSession session = new ScriptedSession();
        private boolean outboundDone;
        private boolean inboundDone;

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) throws SSLException {
            return wrap.apply(srcs[offset], dst);
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) throws SSLException {
            return unwrap.apply(src, dsts[offset]);
        }

        @Override
        public Runnable getDelegatedTask() {
            return null;
        }

        @Override
        public void closeInbound() {
            inboundDone = true;
        }

        @Override
        public boolean isInboundDone() {
            return inboundDone;
        }

        @Override
        public void closeOutbound() {
            outboundDone = true;
        }

        @Override
        public boolean isOutboundDone() {
            return outboundDone;
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return new String[0];
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return new String[0];
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            // scripted: no cipher suites
        }

        @Override
        public String[] getSupportedProtocols() {
            return new String[0];
        }

        @Override
        public String[] getEnabledProtocols() {
            return new String[0];
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            // scripted: no protocols
        }

        @Override
        public SSLSession getSession() {
            return session;
        }

        @Override
        public void beginHandshake() {
            // the scripted status says what the handshake needs
        }

        @Override
        public HandshakeStatus getHandshakeStatus() {
            return handshakeStatus;
        }

        @Override
        public void setUseClientMode(boolean mode) {
            // scripted: server side
        }

        @Override
        public boolean getUseClientMode() {
            return false;
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            // scripted: no client authentication
        }

        @Override
        public boolean getNeedClientAuth() {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {
            // scripted: no client authentication
        }

        @Override
        public boolean getWantClientAuth() {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            // scripted: one session
        }

        @Override
        public boolean getEnableSessionCreation() {
            return true;
        }
    }

    /** A session that only has sizes, which a test enlarges as the JDK's engine does. */
    private static final class ScriptedSession implements SSLSession {

        volatile int packetSize = SIZE;
        volatile int applicationSize = SIZE;

        @Override
        public int getPacketBufferSize() {
            return packetSize;
        }

        @Override
        public int getApplicationBufferSize() {
            return applicationSize;
        }

        @Override
        public byte[] getId() {
            return new byte[0];
        }

        @Override
        public SSLSessionContext getSessionContext() {
            return null;
        }

        @Override
        public long getCreationTime() {
            return 0;
        }

        @Override
        public long getLastAccessedTime() {
            return 0;
        }

        @Override
        public void invalidate() {
            // nothing to invalidate
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        public void putValue(String name, Object value) {
            // no values
        }

        @Override
        public Object getValue(String name) {
            return null;
        }

        @Override
        public void removeValue(String name) {
            // no values
        }

        @Override
        public String[] getValueNames() {
            return new String[0];
        }

        @Override
        public Certificate[] getPeerCertificates() {
            return new Certificate[0];
        }

        @Override
        public Certificate[] getLocalCertificates() {
            return new Certificate[0];
        }

        @Override
        public Principal getPeerPrincipal() {
            return null;
        }

        @Override
        public Principal getLocalPrincipal() {
            return null;
        }

        @Override
        public String getCipherSuite() {
            return "SCRIPTED";
        }

        @Override
        public String getProtocol() {
            return "SCRIPTED";
        }

        @Override
        public String getPeerHost() {
            return null;
        }

        @Override
        public int getPeerPort() {
            return -1;
        }
    }
}
