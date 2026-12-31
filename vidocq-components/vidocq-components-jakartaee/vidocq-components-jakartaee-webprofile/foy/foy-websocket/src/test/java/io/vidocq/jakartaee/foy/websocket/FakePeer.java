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

import io.vidocq.jakartaee.foy.spi.websocket.WebSocketPeer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A transport that records what the session writes. Like Chappe's peer, it is thread-safe, each
 * send returns once its frame is recorded, and a send after the close fails with
 * {@code IOException("WebSocket closed")}. A test can hold every write ({@link #blockWrites()}) or
 * make the peer vanish ({@link #vanish()}): the held writes and the later ones then fail.
 *
 * <p>A close answers whether it sent the Close frame. A test can have another Close come first
 * ({@link #anotherCloseCameFirst()}), hold a close before its frame goes out ({@link #holdCloseFrames()})
 * or before it answers ({@link #holdCloseAnswers()}), and have the write of the Close frame fail
 * ({@link #failCloses()}).
 */
final class FakePeer implements WebSocketPeer {

    static final InetSocketAddress REMOTE = new InetSocketAddress("192.0.2.7", 51_000);

    /** The bound of every wait of the fake, so a broken test fails instead of hanging. */
    private static final long WAIT_SECONDS = 10;

    /** The data frames written, in order: a {@code String} per text, a {@code byte[]} per binary. */
    final List<Object> messages = new CopyOnWriteArrayList<>();
    /** The parts written, in order: {@code text:} or {@code binary:}, the part, then whether it is the last. */
    final List<String> parts = new CopyOnWriteArrayList<>();
    /** The message sent in parts that has not ended; the session lets no other one in. */
    private final StringBuilder unfinished = new StringBuilder();
    private volatile boolean inParts;
    final List<String> controls = new CopyOnWriteArrayList<>();
    /** The control frames written, as {@link #controls} lists them, to wait for. */
    final BlockingQueue<String> sentControls = new LinkedBlockingQueue<>();
    final CountDownLatch closed = new CountDownLatch(1);
    /** Counted down when a write starts, before it is held. */
    final CountDownLatch writing = new CountDownLatch(1);
    /** Counted down when a close is held ({@link #holdCloseFrames()}, {@link #holdCloseAnswers()}). */
    final CountDownLatch closeHeld = new CountDownLatch(1);
    /** Counted down when the session cuts the connection ({@link #abort()}). */
    final CountDownLatch aborted = new CountDownLatch(1);

    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile boolean overlapped;
    private volatile boolean open = true;
    private volatile boolean vanished;
    private volatile CountDownLatch gate;
    private volatile int closeCode = -1;
    private volatile String closeReason;
    private volatile boolean anotherCloseFirst;
    private volatile CountDownLatch closeGate;
    private volatile boolean holdBeforeTheFrame;
    private volatile boolean closesFail;
    private volatile int maxMessageSize = -1;
    /** The last idle timeout the session gave the transport, {@code null} before any. */
    private final AtomicReference<Duration> idleTimeout = new AtomicReference<>();
    /** Armed by {@link #holdNextLimit()}: the next limit waits on it. */
    private volatile CountDownLatch limitGate;
    private volatile CountDownLatch heldLimit;
    /** Counted down when a limit is held ({@link #holdNextLimit()}). */
    final CountDownLatch limitHeld = new CountDownLatch(1);

    /** Holds every write until {@link #releaseWrites()} or {@link #vanish()}. */
    void blockWrites() {
        gate = new CountDownLatch(1);
    }

    void releaseWrites() {
        CountDownLatch held = gate;
        if (held != null) {
            held.countDown();
        }
    }

    /** The TCP connection is cut: the held writes and every later one fail. */
    void vanish() {
        vanished = true;
        open = false;
        releaseWrites();
    }

    /**
     * Cuts the connection, as chappe's abort does: no Close frame, the held writes and every later one fail, and a
     * held close returns without sending its frame. The transport's report of the cut (1006) is the test's to give.
     */
    @Override
    public void abort() {
        aborted.countDown();
        vanish();
        releaseClose();
    }

    /**
     * The next close finds that another Close came first, which its check of {@link #isOpen()} could not see:
     * the peer's, or the undeploy's. It sends nothing and answers {@code false}; the connection is closing.
     */
    void anotherCloseCameFirst() {
        anotherCloseFirst = true;
    }

    /**
     * Holds the next close before its frame goes out, as a send the peer does not read holds it, until
     * {@link #releaseClose()}; the peer still reads as open meanwhile.
     */
    void holdCloseFrames() {
        holdBeforeTheFrame = true;
        closeGate = new CountDownLatch(1);
    }

    /**
     * Holds the next close once it took effect, its frame sent or another Close found first, before it answers,
     * until {@link #releaseClose()}; the peer no longer reads as open meanwhile.
     */
    void holdCloseAnswers() {
        holdBeforeTheFrame = false;
        closeGate = new CountDownLatch(1);
    }

    /**
     * The write of the next Close frame fails, as on a connection that broke: the close throws an
     * {@code IOException}, nothing went out, and the peer still reads as open until the transport notices.
     */
    void failCloses() {
        closesFail = true;
    }

    void releaseClose() {
        CountDownLatch held = closeGate;
        if (held != null) {
            held.countDown();
        }
    }

    /** Whether two writes ever ran at once. */
    boolean overlapped() {
        return overlapped;
    }

    int closeCode() {
        return closeCode;
    }

    String closeReason() {
        return closeReason;
    }

    /** The text messages written, in order. */
    List<String> texts() {
        return messages.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }

    @Override
    public void sendText(String text) throws IOException {
        write(text);
    }

    @Override
    public void sendBinary(ByteBuffer data) throws IOException {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        write(bytes);
    }

    /** Recorded among {@link #messages} once the last part is written, a binary one as its text. */
    @Override
    public void sendTextPart(String part, boolean last) throws IOException {
        writePart("text:", part, last);
    }

    @Override
    public void sendBinaryPart(ByteBuffer part, boolean last) throws IOException {
        writePart("binary:", StandardCharsets.UTF_8.decode(part).toString(), last);
    }

    private void writePart(String kind, String part, boolean last) throws IOException {
        inParts = false;
        parts.add(kind + part + "|" + last);
        unfinished.append(part);
        if (last) {
            write(unfinished.toString());
            unfinished.setLength(0);
        }
        inParts = !last;
    }

    @Override
    public void sendPing(ByteBuffer data) throws IOException {
        control("ping", data);
    }

    @Override
    public void sendPong(ByteBuffer data) throws IOException {
        control("pong", data);
    }

    /**
     * Sends the Close frame unless the closing handshake began: another Close went out or came in first. Like
     * chappe, whose write lock is taken interruptibly, a call on an interrupted thread writes nothing and throws an
     * {@link InterruptedIOException}, the interrupt still set.
     */
    @Override
    public boolean close(int code, String reason) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Interrupted while acquiring the write lock");
        }
        if (holdBeforeTheFrame) {
            awaitCloseGate();
        }
        if (closesFail) {
            throw new IOException("Broken pipe");
        }
        if (!open) {
            return false;
        }
        boolean sent = closeNow(code, reason);
        if (!holdBeforeTheFrame) {
            awaitCloseGate();
        }
        return sent;
    }

    /**
     * Sends the Close frame at once, never held nor failing: the transport's own Close, or the peer's as the
     * transport echoes it, which a test makes come before the session's.
     */
    boolean closeNow(int code, String reason) {
        if (!open) {
            return false;
        }
        open = false;
        boolean sent = !anotherCloseFirst;
        if (sent) {
            closeCode = code;
            closeReason = reason;
            closed.countDown();
        }
        return sent;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public InetSocketAddress remoteAddress() {
        return REMOTE;
    }

    @Override
    public boolean isSecure() {
        return false;
    }

    @Override
    public void maxMessageSize(int bytes) {
        CountDownLatch held = limitGate;
        if (held != null) {
            limitGate = null;
            limitHeld.countDown();
            try {
                if (!held.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the held limit was never released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        maxMessageSize = bytes;
    }

    /** Holds the next limit the session gives, before it takes effect, until {@link #releaseLimit()}. */
    void holdNextLimit() {
        limitGate = new CountDownLatch(1);
        heldLimit = limitGate;
    }

    void releaseLimit() {
        heldLimit.countDown();
    }

    /** The last limit of a message the session gave the transport, {@code -1} before any. */
    int maxMessageSize() {
        return maxMessageSize;
    }

    @Override
    public void idleTimeout(Duration timeout) {
        idleTimeout.set(timeout);
    }

    /** The last idle timeout the session gave the transport, {@code null} when it kept the transport's own. */
    Duration idleTimeout() {
        return idleTimeout.get();
    }

    private void control(String kind, ByteBuffer data) throws IOException {
        requireWritable();
        String control = kind + ":" + StandardCharsets.UTF_8.decode(data);
        controls.add(control);
        sentControls.add(control);
    }

    private void write(Object message) throws IOException {
        if (inParts) {
            throw new IllegalStateException("a message between two parts of another");
        }
        if (inFlight.incrementAndGet() > 1) {
            overlapped = true;
        }
        try {
            writing.countDown();
            awaitGate();
            requireWritable();
            messages.add(message);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private void awaitGate() throws IOException {
        CountDownLatch held = gate;
        if (held == null) {
            return;
        }
        try {
            if (!held.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("the test never released the write");
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while the write was held");
        }
    }

    /** Holds a close the test asked to hold; unchecked, so a test may close the peer from a lambda. */
    private void awaitCloseGate() {
        CountDownLatch held = closeGate;
        if (held == null) {
            return;
        }
        closeHeld.countDown();
        try {
            if (!held.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test never released the close");
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while the close was held");
        }
    }

    private void requireWritable() throws IOException {
        if (vanished || !open) {
            throw new IOException("WebSocket closed");
        }
    }
}
