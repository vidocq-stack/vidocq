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
package io.vidocq.huygens.core.internal;

import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.concurrent.ManageableThread;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicLong;

/**
 * H5 (PLAN.md): the engine's {@link ManagedThreadFactory}.
 *
 * <p>The context is captured once, on the thread that creates the factory — the spec
 * javadoc assigns each task "the application component context of the component instance
 * that created (looked-up) this ManagedThreadFactory instance" — and applied around every
 * task the factory's threads run.
 *
 * <p>{@code virtual} selects virtual threads (decision D4 for the executors' own pools;
 * the default factory is platform since D4 was revised on 2026-12-25: the spec default is
 * {@code virtual = false} and the Concurrency TCK probes {@code ManageableThread} by
 * running a returned thread's target directly, which a virtual thread never does).
 * Virtual threads do not implement {@link ManageableThread}, per the spec javadoc.
 * Platform threads implement it: {@link ManageableThread#isShutdown()} reads the factory's
 * shutdown mark, set by {@link #shutdown()} when the owning resource is destroyed.
 */
public final class HuygensManagedThreadFactory implements ManagedThreadFactory {

    private final ContextCapture.CapturedContext captured;
    private final boolean virtual;
    private final int priority;
    private final AtomicLong counter = new AtomicLong();
    private volatile boolean shutdown;

    public HuygensManagedThreadFactory(ContextCapture capture, boolean virtual, int priority) {
        this(capture, Map.of(), virtual, priority);
    }

    /**
     * A factory whose single capture honors per-type treatments (PLAN.md point 2): the
     * {@code context} attribute of a {@code @ManagedThreadFactoryDefinition} names the
     * {@code ContextService} whose propagated/cleared/unchanged lists apply.
     */
    public HuygensManagedThreadFactory(ContextCapture capture, Map<String, ContextTreatment> treatments,
            boolean virtual, int priority) {
        if (priority < Thread.MIN_PRIORITY || priority > Thread.MAX_PRIORITY) {
            throw new IllegalArgumentException("priority " + priority + " outside ["
                    + Thread.MIN_PRIORITY + ", " + Thread.MAX_PRIORITY + "]");
        }
        this.captured = capture.capture(Map.of(), treatments);
        this.virtual = virtual;
        this.priority = priority;
    }

    @Override
    public Thread newThread(Runnable task) {
        if (shutdown) {
            // Concurrency 3.1, ManagedThreadFactory provider requirements: a stopped
            // instance refuses every subsequent call.
            throw new IllegalStateException("the ManagedThreadFactory instance is stopped");
        }
        Objects.requireNonNull(task, "task");
        Runnable contextual = () -> runWithContext(task);
        String name = "huygens-thread-" + counter.incrementAndGet();
        if (virtual) {
            // Virtual threads always run at NORM_PRIORITY and do not implement ManageableThread.
            return Thread.ofVirtual().name(name).unstarted(contextual);
        }
        var thread = new HuygensManageableThread(contextual, name, this);
        thread.setPriority(priority);
        return thread;
    }

    @Override
    public ForkJoinWorkerThread newThread(ForkJoinPool pool) {
        if (shutdown) {
            throw new IllegalStateException("the ManagedThreadFactory instance is stopped");
        }
        // A ForkJoinWorkerThread is always a platform thread; the context is established
        // once per thread (onStart) and restored on termination, per the spec javadoc.
        return new HuygensForkJoinWorkerThread(pool, captured);
    }

    /** Marks every thread created by this factory for shutdown (the {@link ManageableThread} contract). */
    public void shutdown() {
        shutdown = true;
    }

    private boolean isShutdown() {
        return shutdown;
    }

    private void runWithContext(Runnable task) {
        ContextCapture.Restorer restorer = captured.begin();
        try {
            task.run();
        } finally {
            restorer.endContext();
        }
    }

    /** A platform thread that answers the {@link ManageableThread} contract. */
    private static final class HuygensManageableThread extends Thread implements ManageableThread {

        private final HuygensManagedThreadFactory owner;

        HuygensManageableThread(Runnable target, String name, HuygensManagedThreadFactory owner) {
            super(target, name);
            this.owner = owner;
        }

        @Override
        public boolean isShutdown() {
            return owner.isShutdown();
        }
    }

    /** A ForkJoin worker that establishes the captured context once, on start. */
    private static final class HuygensForkJoinWorkerThread extends ForkJoinWorkerThread {

        private final ContextCapture.CapturedContext captured;
        private ContextCapture.Restorer restorer;

        HuygensForkJoinWorkerThread(ForkJoinPool pool, ContextCapture.CapturedContext captured) {
            super(pool);
            this.captured = captured;
        }

        @Override
        protected void onStart() {
            restorer = captured.begin();
        }

        @Override
        protected void onTermination(Throwable exception) {
            if (restorer != null) {
                restorer.endContext();
            }
        }
    }
}
