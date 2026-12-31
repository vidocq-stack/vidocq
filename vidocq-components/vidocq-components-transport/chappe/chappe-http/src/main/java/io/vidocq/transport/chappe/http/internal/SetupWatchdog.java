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
package io.vidocq.transport.chappe.http.internal;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounds the setup of a client's connection as a whole: a virtual thread closes it once {@code timeout} has
 * passed, which ends the connect, the TLS handshake or the read of the server's first bytes in progress. The socket's
 * read timeout bounds each read only: a server that sends one byte just within it, again and again, would hold the
 * caller for as long as it likes (BUG-20261210-5). The resolution of the host name, which closing the socket does not
 * end, is waited for until the same deadline at most (BUG-20261210-77).
 * <p>
 * The setup and the watchdog race on one state: the setup either ends before the deadline, and the watchdog leaves
 * the socket alone, or fails with a {@link SocketTimeoutException}, never both.
 */
public final class SetupWatchdog {

    /**
     * Resolves the host name of a target: {@link InetAddress#getByName}, or a stand-in of a test. It may block for as
     * long as the system resolver likes; {@link #resolve} bounds the wait for it.
     */
    @FunctionalInterface
    public interface Resolver {
        InetAddress resolve(String host) throws IOException;
    }

    private static final int RUNNING = 0;
    private static final int DONE = 1;
    private static final int EXPIRED = 2;

    /** The longest timeout applied: a longer one would overflow the arithmetic in nanoseconds. */
    private static final Duration MAX_TIMEOUT = Duration.ofNanos(Long.MAX_VALUE / 4);

    private final AtomicInteger state = new AtomicInteger(RUNNING);
    private final Duration timeout;
    private final String subject;
    private final long deadlineNanos;
    private Thread thread;

    private SetupWatchdog(Duration timeout, String subject) {
        this.timeout = timeout.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : timeout;
        this.subject = subject;
        this.deadlineNanos = System.nanoTime() + this.timeout.toNanos();
    }

    /**
     * Starts the watchdog of the setup of {@code connection}.
     *
     * @param subject what is bounded, which the timeout names ({@code "The connection setup to host:443"})
     */
    public static SetupWatchdog start(Closeable connection, Duration timeout, String subject) {
        var watchdog = new SetupWatchdog(timeout, subject);
        watchdog.thread =
                Thread.ofVirtual().name("chappe-client-setup").start(() -> watchdog.closeAtTheDeadline(connection));
        return watchdog;
    }

    private void closeAtTheDeadline(Closeable connection) {
        try {
            Thread.sleep(timeout);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return; // the setup ended first
        }
        if (state.compareAndSet(RUNNING, EXPIRED)) {
            try {
                connection.close();
            } catch (IOException _) {
                // closed already: the setup fails either way
            }
        }
    }

    /**
     * Resolves {@code host} with {@code resolver} on a virtual thread of its own, and waits for it until the deadline
     * of the setup at most. The system resolver cannot be cut: past the deadline, the caller is released and the
     * resolution ends on its own, bounded by the resolver's timeouts (BUG-20261210-77).
     *
     * @throws SocketTimeoutException if the deadline passes first
     * @throws IOException what the resolver threw, an {@link java.net.UnknownHostException} for a name it does not
     *     know; an {@link InterruptedIOException} if the caller is interrupted while it waits; an {@code IOException}
     *     whose cause is the {@link Error} the resolver threw, so that the caller closes its socket as for any other
     *     failure of the setup. A {@link RuntimeException} of the resolver is thrown as it is. Either comes at once:
     *     {@code completeAsync} completes the lookup with whatever its task throws, so the caller never waits for the
     *     deadline to get a timeout that hides it
     */
    public InetAddress resolve(String host, Resolver resolver) throws IOException {
        var lookup = new CompletableFuture<InetAddress>()
                .completeAsync(
                        () -> {
                            try {
                                return resolver.resolve(host);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        },
                        task -> Thread.ofVirtual().name("chappe-client-resolve").start(task));
        try {
            return lookup.get(Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException _) {
            throw new SocketTimeoutException(
                    "The resolution of " + host + " took longer than the " + timeout.toMillis() + " ms of the setup");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while resolving " + host);
        } catch (ExecutionException e) {
            throw resolverFailure(host, e.getCause());
        }
    }

    /** What the resolver threw, as the caller of {@link #resolve} gets it. */
    private static IOException resolverFailure(String host, Throwable cause) {
        return switch (cause) {
            case UncheckedIOException unchecked -> unchecked.getCause();
            case RuntimeException runtime -> throw runtime;
            default -> new IOException("The resolution of " + host + " failed: " + cause, cause);
        };
    }

    /**
     * The setup succeeded: the watchdog stops.
     *
     * @throws SocketTimeoutException if the deadline passed first; the watchdog closed the socket, or is closing it
     */
    public void done() throws SocketTimeoutException {
        thread.interrupt();
        if (!state.compareAndSet(RUNNING, DONE)) throw timedOut(null);
    }

    /**
     * The setup failed with {@code failure}: the watchdog stops. The caller then throws {@code failure}.
     *
     * @throws SocketTimeoutException caused by {@code failure}, when the watchdog closed the socket under the setup
     */
    public void failed(Exception failure) throws SocketTimeoutException {
        thread.interrupt();
        if (!state.compareAndSet(RUNNING, DONE)) throw timedOut(failure);
    }

    private SocketTimeoutException timedOut(Exception cause) {
        var timedOut = new SocketTimeoutException(subject + " took longer than " + timeout.toMillis() + " ms");
        if (cause != null) timedOut.initCause(cause);
        return timedOut;
    }
}
