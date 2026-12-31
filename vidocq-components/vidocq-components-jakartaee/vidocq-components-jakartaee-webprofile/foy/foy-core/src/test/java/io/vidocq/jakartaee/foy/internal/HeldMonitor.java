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
package io.vidocq.jakartaee.foy.internal;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * An application thread that holds {@code synchronized (target)}, as application code and CDI containers do on the
 * session, the {@code AsyncContext} or the {@code ServletContext} they received, until it is closed. What the
 * container does meanwhile is run with {@link #within}: it must not wait for the monitor.
 */
public final class HeldMonitor implements AutoCloseable {

    private static final Duration PATIENCE = Duration.ofSeconds(5);

    private final CountDownLatch release = new CountDownLatch(1);
    private final Thread holder;

    private HeldMonitor(Object target) throws InterruptedException {
        var held = new CountDownLatch(1);
        holder = Thread.ofVirtual().name("application-holding-the-monitor").start(() -> {
            synchronized (target) {
                held.countDown();
                awaitQuietly(release);
            }
        });
        assertTrue(held.await(PATIENCE.toSeconds(), TimeUnit.SECONDS), "the application thread never got the monitor");
    }

    /** Holds the monitor of {@code target} on another thread until this is closed. */
    public static HeldMonitor on(Object target) throws InterruptedException {
        return new HeldMonitor(target);
    }

    /**
     * Runs {@code action} on another thread and fails when it has not returned in a few seconds, as it would never
     * return while it waits for the monitor of this holder. An exception it throws is rethrown here.
     */
    public static void within(String what, Runnable action) throws InterruptedException {
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().name("container-work").start(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        if (!thread.join(PATIENCE)) {
            thread.interrupt();
            fail(what + " is blocked behind a monitor the application holds");
        }
        if (failure.get() instanceof RuntimeException e) throw e;
        if (failure.get() instanceof Error e) throw e;
        if (failure.get() != null) throw new IllegalStateException(failure.get());
    }

    /** Releases the monitor. */
    @Override
    public void close() throws InterruptedException {
        release.countDown();
        holder.join(PATIENCE);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
