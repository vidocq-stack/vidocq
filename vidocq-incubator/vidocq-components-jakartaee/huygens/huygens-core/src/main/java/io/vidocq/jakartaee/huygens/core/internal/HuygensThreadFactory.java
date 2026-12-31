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
package io.vidocq.jakartaee.huygens.core.internal;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The {@link ManagedThreadFactory} of Huygens. The context of the thread that
 * creates the factory is captured once, when the factory is created, and every
 * thread the factory creates runs its tasks in that context, on whatever thread
 * called {@code newThread}.
 * <p>
 * The factory creates platform {@link HuygensThread} instances, which implement
 * {@link jakarta.enterprise.concurrent.ManageableThread}, or virtual threads when
 * asked for them. Virtual threads cannot be {@link jakarta.enterprise.concurrent.ManageableThread}:
 * they are plain threads, as the specification states. A factory also provides the
 * {@link ForkJoinWorkerThread}s of a {@link ForkJoinPool}: the context is established
 * once, for the whole life of the worker thread, and not reset between the tasks it
 * runs.
 * <p>
 * {@code Huygens.shutdown(ManagedThreadFactory)} stops the factory: the threads it
 * creates from now on are born shut down (their task never runs, the thread is
 * interrupted when it starts) and the threads not terminated yet are interrupted.
 */
public final class HuygensThreadFactory implements ManagedThreadFactory {

    private final String name;
    private final ThreadGroup group;
    // The context of the factory creation thread, applied to every task the threads run.
    private final ContextCapture capture;
    private final int priority;
    private final boolean virtual;
    private final AtomicInteger count = new AtomicInteger();
    // The threads created and not terminated yet.
    private final Set<Thread> threads = ConcurrentHashMap.newKeySet();
    private volatile boolean shutdown;

    public HuygensThreadFactory(String name, ContextService context, int priority, boolean virtual) {
        this.name = Objects.requireNonNull(name);
        this.group = Thread.currentThread().getThreadGroup();
        this.capture = context instanceof HuygensContextService huygens ? huygens.captureContext() : null;
        this.priority = priority;
        this.virtual = virtual;
    }

    @Override
    public Thread newThread(Runnable task) {
        Objects.requireNonNull(task);
        String threadName = name + "-" + count.incrementAndGet();
        if (virtual) {
            Thread thread = Thread.ofVirtual().name(threadName).unstarted(() -> runVirtual(task));
            if (!shutdown) {
                threads.add(thread);
            }
            return thread;
        }
        HuygensThread thread = new HuygensThread(this, group, task, capture, threadName, priority);
        if (shutdown) {
            // Born shut down: the task never runs, the thread is interrupted when it starts.
            thread.markShutdown();
        } else {
            threads.add(thread);
        }
        return thread;
    }

    /** Runs a task on a virtual thread, which cannot carry the shutdown mark itself. */
    private void runVirtual(Runnable task) {
        try {
            if (shutdown) {
                Thread.currentThread().interrupt();
                return;
            }
            if (capture != null) {
                capture.run(task);
            } else {
                task.run();
            }
        } finally {
            threads.remove(Thread.currentThread());
        }
    }

    @Override
    public ForkJoinWorkerThread newThread(ForkJoinPool pool) {
        return new ContextualForkJoinWorkerThread(pool, capture);
    }

    /** Called by a thread when it terminates, to stop tracking it. */
    void threadDone(Thread thread) {
        threads.remove(thread);
    }

    /**
     * Stops the factory: the threads it creates from now on are born shut down, and
     * the threads not terminated yet are marked shut down and interrupted.
     */
    public void shutdownByHuygens() {
        shutdown = true;
        for (Thread thread : threads) {
            if (thread instanceof HuygensThread huygens) {
                huygens.markShutdown();
            }
            thread.interrupt();
        }
    }

    /**
     * The fork/join worker thread of a pool built on this factory: its whole life
     * runs in the context captured at the factory creation, established once and not
     * reset between the tasks it runs.
     */
    private static final class ContextualForkJoinWorkerThread extends ForkJoinWorkerThread {

        private final ContextCapture capture;

        private ContextualForkJoinWorkerThread(ForkJoinPool pool, ContextCapture capture) {
            super(pool);
            this.capture = capture;
        }

        @Override
        public void run() {
            if (capture == null) {
                super.run();
            } else {
                capture.run(super::run);
            }
        }
    }
}
