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

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The {@link RunnableFuture} the managed executor of Huygens creates for a
 * submitted task. When the task implements {@link ManagedTask}, its
 * {@link ManagedTaskListener} is notified of the lifecycle events:
 * {@code taskSubmitted} when the executor accepts the task, {@code taskStarting}
 * and {@code taskDone} when it runs, {@code taskAborted} and {@code taskDone}
 * when it is cancelled before it starts. A listener that throws never breaks
 * the task: its failure is swallowed.
 * <p>
 * The context of the submitting thread is captured at construction. The events
 * fired from {@link #run()} already run in the context the executor applied;
 * the events fired from {@link #cancel(boolean)} apply this capture, so the
 * listener sees the submitting context on whatever thread cancelled the task.
 */
public final class HuygensFutureTask<V> implements RunnableFuture<V> {

    private final FutureTask<V> delegate;
    private final Object task;
    private final ManagedTaskListener listener;
    private final ContextCapture capture;
    private final AtomicBoolean doneFired = new AtomicBoolean();
    private volatile ManagedExecutorService executor;

    public HuygensFutureTask(Runnable runnable, V result, HuygensContextService context) {
        this.delegate = new FutureTask<>(runnable, result);
        this.task = runnable;
        this.listener = runnable instanceof ManagedTask managed ? managed.getManagedTaskListener() : null;
        this.capture = context != null ? context.captureContext() : null;
    }

    public HuygensFutureTask(java.util.concurrent.Callable<V> callable, HuygensContextService context) {
        this.delegate = new FutureTask<>(callable);
        this.task = callable;
        this.listener = callable instanceof ManagedTask managed ? managed.getManagedTaskListener() : null;
        this.capture = context != null ? context.captureContext() : null;
    }

    /** Fires {@code taskSubmitted}; called by the executor on the submitting thread. */
    public void taskSubmitted(ManagedExecutorService executor) {
        this.executor = executor;
        if (listener != null) {
            fire(() -> listener.taskSubmitted(this, executor, task));
        }
    }

    @Override
    public void run() {
        if (isDone()) {
            // Cancelled before it started: cancel() already fired the events.
            return;
        }
        if (listener != null) {
            fire(() -> listener.taskStarting(this, executor, task));
        }
        try {
            delegate.run();
        } finally {
            if (listener != null && doneFired.compareAndSet(false, true)) {
                Throwable error = failure();
                fire(() -> listener.taskDone(this, executor, task, error));
            }
        }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        boolean cancelled = delegate.cancel(mayInterruptIfRunning);
        if (cancelled && listener != null && doneFired.compareAndSet(false, true)) {
            CancellationException cause = new CancellationException();
            if (capture != null) {
                capture.run(() -> {
                    fire(() -> listener.taskAborted(this, executor, task, cause));
                    fire(() -> listener.taskDone(this, executor, task, cause));
                });
            } else {
                fire(() -> listener.taskAborted(this, executor, task, cause));
                fire(() -> listener.taskDone(this, executor, task, cause));
            }
        }
        return cancelled;
    }

    /** The failure of the task, or null when it completed normally. */
    private Throwable failure() {
        try {
            delegate.get();
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (CancellationException e) {
            return e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }

    /** Runs the listener action, swallowing any failure it throws. */
    private void fire(Runnable action) {
        try {
            action.run();
        } catch (Throwable ignored) {
            // A throwing listener must not break the task nor hang the get().
        }
    }

    @Override
    public boolean isCancelled() {
        return delegate.isCancelled();
    }

    @Override
    public boolean isDone() {
        return delegate.isDone();
    }

    @Override
    public V get() throws InterruptedException, ExecutionException {
        return delegate.get();
    }

    @Override
    public V get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return delegate.get(timeout, unit);
    }
}
