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

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedTaskListener;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * The {@link FutureTask} a managed executor submits to its delegate, carrying the
 * {@link ManagedTaskListener} callbacks the spec javadoc requires: {@code taskStarting}
 * before the run, and in {@link #done()} — which the JDK invokes exactly once, from
 * whichever thread finishes the future first — {@code taskAborted} then {@code taskDone}
 * on a cancellation, {@code taskDone} with the task's failure or {@code null} otherwise.
 * {@code taskSubmitted} is invoked by the executor before handing the future to the
 * delegate, so the task cannot enter the starting state before it completed.
 */
final class ManagedFutureTask<V> extends FutureTask<V> {

    private final ManagedExecutorService owner;
    private final Object task;
    private final ManagedTaskListener listener;
    /** Optional queue offered this future on completion — the managed invokeAny completion tracking. */
    private final BlockingQueue<ManagedFutureTask<V>> completionQueue;

    ManagedFutureTask(Callable<V> callable, ManagedExecutorService owner, Object task,
            ManagedTaskListener listener, BlockingQueue<ManagedFutureTask<V>> completionQueue) {
        super(callable);
        this.owner = owner;
        this.task = task;
        this.listener = listener;
        this.completionQueue = completionQueue;
    }

    ManagedFutureTask(Runnable runnable, V result, ManagedExecutorService owner, Object task,
            ManagedTaskListener listener, BlockingQueue<ManagedFutureTask<V>> completionQueue) {
        super(runnable, result);
        this.owner = owner;
        this.task = task;
        this.listener = listener;
        this.completionQueue = completionQueue;
    }

    @Override
    public void run() {
        if (listener != null) {
            listener.taskStarting(this, owner, task);
        }
        super.run();
    }

    @SuppressWarnings("java:S899") // the completion queue is an unbounded LinkedBlockingQueue: offer never fails
    @Override
    protected void done() {
        try {
            if (listener == null) {
                return;
            }
            if (isCancelled()) {
                var cancelled = new CancellationException("the task was cancelled");
                listener.taskAborted(this, owner, task, cancelled);
                listener.taskDone(this, owner, task, cancelled);
                return;
            }
            Throwable failure = null;
            try {
                get();
            } catch (ExecutionException e) {
                failure = e.getCause();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            listener.taskDone(this, owner, task, failure);
        } finally {
            if (completionQueue != null) {
                completionQueue.offer(this);
            }
        }
    }
}
