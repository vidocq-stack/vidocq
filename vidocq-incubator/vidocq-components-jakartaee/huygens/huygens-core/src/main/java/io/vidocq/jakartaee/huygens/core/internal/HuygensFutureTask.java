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
import java.util.concurrent.atomic.AtomicReference;

/**
 * The {@link RunnableFuture} the managed executor of Huygens creates for a
 * submitted task. When the task implements {@link ManagedTask}, its
 * {@link ManagedTaskListener} is notified of the lifecycle events:
 * {@code taskSubmitted} when the executor accepts the task, {@code taskStarting}
 * and {@code taskDone} when it runs, {@code taskAborted} and {@code taskDone}
 * when it is cancelled before it starts. A listener that throws never breaks
 * the task: its failure is swallowed.
 * <p>
 * The context of the submitting thread is captured at construction and applied
 * by {@link #run()} around the task itself: when a snapshot {@code begin()} throws,
 * the task never runs and the future completes exceptionally with that failure,
 * so {@code get()} does not hang. The events fired from {@link #cancel(boolean)}
 * apply this capture, so the listener sees the submitting context on whatever
 * thread cancelled the task.
 * <p>
 * Sealed: the scheduled future of Huygens extends it
 * ({@link HuygensScheduledFuture}).
 */
public sealed class HuygensFutureTask<V> extends FutureTask<V> implements HuygensContextService.Contextual
        permits HuygensScheduledFuture {

    private final Object task;
    private final ManagedTaskListener listener;
    private final ContextCapture capture;
    private final AtomicBoolean doneFired = new AtomicBoolean();
    private final AtomicReference<ManagedExecutorService> executor = new AtomicReference<>();

    public HuygensFutureTask(Runnable runnable, V result, HuygensContextService context) {
        super(runnable, result);
        this.task = runnable;
        this.listener = runnable instanceof ManagedTask managed ? managed.getManagedTaskListener() : null;
        this.capture = context != null ? context.captureContext() : null;
    }

    public HuygensFutureTask(java.util.concurrent.Callable<V> callable, HuygensContextService context) {
        super(callable);
        this.task = callable;
        this.listener = callable instanceof ManagedTask managed ? managed.getManagedTaskListener() : null;
        this.capture = context != null ? context.captureContext() : null;
    }

    /** Fires {@code taskSubmitted}; called by the executor on the submitting thread. */
    public void taskSubmitted(ManagedExecutorService executor) {
        this.executor.set(executor);
        if (listener != null) {
            fire(() -> listener.taskSubmitted(this, this.executor.get(), task));
        }
    }

    @Override
    @SuppressWarnings("java:S1181") // The future must complete exceptionally even when the context cannot be applied because of an Error.
    // A cancelled task fires no event from its own thread: cancel() fires taskAborted then taskDone.
    public void run() {
        if (isDone()) {
            // Cancelled before it started: cancel() already fired the events.
            return;
        }
        Runnable body = () -> {
            if (listener != null) {
                fire(() -> listener.taskStarting(this, executor.get(), task));
            }
            try {
                super.run();
            } finally {
                if (listener != null && !isCancelled() && doneFired.compareAndSet(false, true)) {
                    Throwable error = failure();
                    fire(() -> listener.taskDone(this, executor.get(), task, error));
                }
            }
        };
        try {
            if (capture != null) {
                capture.run(body);
            } else {
                body.run();
            }
        } catch (Throwable t) {
            // The context could not be applied (a snapshot begin() threw): the task
            // never ran. Complete the future exceptionally so that get() does not hang.
            setException(t);
            if (listener != null && !isCancelled() && doneFired.compareAndSet(false, true)) {
                Throwable error = failure();
                fire(() -> listener.taskDone(this, executor.get(), task, error));
            }
        }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        boolean cancelled = super.cancel(mayInterruptIfRunning);
        if (cancelled) {
            fireCancelEvents();
        }
        return cancelled;
    }

    /**
     * Fires {@code taskAborted} and {@code taskDone}, once, when the task is
     * cancelled. The recurring tasks override this: a successful cancel always
     * fires both, and sets their per-run guard so the run in flight stays silent.
     */
    protected void fireCancelEvents() {
        if (listener != null && doneFired.compareAndSet(false, true)) {
            CancellationException cause = new CancellationException();
            if (capture != null) {
                capture.run(() -> {
                    fire(() -> listener.taskAborted(this, executor.get(), task, cause));
                    fire(() -> listener.taskDone(this, executor.get(), task, cause));
                });
            } else {
                fire(() -> listener.taskAborted(this, executor.get(), task, cause));
                fire(() -> listener.taskDone(this, executor.get(), task, cause));
            }
        }
    }

    /** The failure of the task, or null when it completed normally. */
    private Throwable failure() {
        try {
            get();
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
    @SuppressWarnings("java:S1181") // A listener that throws, even an Error, must not break the task nor hang the get().
    private void fire(Runnable action) {
        try {
            action.run();
        } catch (Throwable _) {
            // A throwing listener must not break the task nor hang the get().
        }
    }

    /**
     * Waits for the result without holding a permit of the executor's bound while
     * the task is not complete yet: a task that blocks on this future of its own
     * executor must give its permit back while it waits (see
     * {@link HuygensExecutor#awaiting(HuygensExecutor.Blocking)}), or a bounded
     * executor deadlocks.
     */
    @Override
    public V get() throws InterruptedException, ExecutionException {
        ManagedExecutorService exec = executor.get();
        if (!isDone() && exec instanceof HuygensExecutor huygens) {
            try {
                return huygens.awaiting(this::getUnwrapped);
            } catch (InterruptedException | ExecutionException e) {
                throw e;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
        return getUnwrapped();
    }

    @Override
    public V get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        ManagedExecutorService exec = executor.get();
        if (!isDone() && exec instanceof HuygensExecutor huygens) {
            try {
                return huygens.awaiting(() -> getTimedUnwrapped(timeout, unit));
            } catch (InterruptedException | ExecutionException | TimeoutException e) {
                throw e;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
        return getTimedUnwrapped(timeout, unit);
    }

    private V getUnwrapped() throws InterruptedException, ExecutionException {
        return super.get();
    }

    private V getTimedUnwrapped(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return super.get(timeout, unit);
    }
}
