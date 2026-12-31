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

import io.vidocq.jakartaee.huygens.core.ExecutorSettings;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The {@link ManagedExecutorService} of Huygens: one thread per task
 * ({@link Executors#newThreadPerTaskExecutor}), virtual or platform depending on
 * the {@link ExecutorSettings}, and at most {@code maxAsync} tasks running at
 * once when the bound is positive (a {@link Semaphore} acquired by each task
 * before it runs). The lifecycle methods of the
 * {@link java.util.concurrent.ExecutorService} interface throw
 * {@link IllegalStateException}: only
 * {@code Huygens.shutdown(ManagedExecutorService)} stops the executor, by
 * rejecting new tasks, cancelling the tasks not complete yet and interrupting
 * the threads.
 */
public final class HuygensExecutor extends AbstractExecutorService implements ManagedExecutorService {

    private final String name;
    private final ContextService context;
    private final ExecutorService delegate;
    private final Semaphore bound;
    // The futures handed to the applications, removed when they complete.
    private final Set<Future<?>> tasks = ConcurrentHashMap.newKeySet();
    private volatile boolean shutdown;

    public HuygensExecutor(String name, ExecutorSettings settings, ContextService context) {
        this.name = Objects.requireNonNull(name);
        this.context = context;
        ThreadFactory factory = settings.virtual()
                ? Thread.ofVirtual().name(name + "-", 0).factory()
                : Thread.ofPlatform().daemon(true).name(name + "-", 0).factory();
        this.delegate = Executors.newThreadPerTaskExecutor(factory);
        this.bound = settings.maxAsync() > 0 ? new Semaphore(settings.maxAsync()) : null;
    }

    @Override
    public void execute(Runnable command) {
        if (shutdown) {
            throw new RejectedExecutionException("Executor '" + name + "' is shut down");
        }
        // The context of the submitting thread is captured here, and applied when the
        // task runs on one of the executor's threads.
        Runnable contextual = context instanceof HuygensContextService huygens
                ? huygens.propagate(command)
                : command;
        boolean tracked = command instanceof Future<?>;
        if (tracked) {
            tasks.add((Future<?>) command);
        }
        try {
            delegate.execute(() -> {
                try {
                    runBounded(contextual);
                } finally {
                    if (tracked) {
                        tasks.remove(command);
                    }
                }
            });
        } catch (RuntimeException | Error e) {
            if (tracked) {
                tasks.remove(command);
            }
            throw e;
        }
    }

    /** Runs the task, holding a permit of the bound while it runs. */
    private void runBounded(Runnable task) {
        if (bound == null) {
            task.run();
            return;
        }
        boolean acquired = false;
        try {
            bound.acquire();
            acquired = true;
            task.run();
        } catch (InterruptedException e) {
            // Shut down while queued: the task never runs. A submission racing the shutdown may
            // have missed the cancellation there, and its get() must not hang.
            if (task instanceof Future<?> future) {
                future.cancel(false);
            }
            Thread.currentThread().interrupt();
        } finally {
            if (acquired) {
                bound.release();
            }
        }
    }

    /**
     * Stops the executor: new tasks are rejected, the tasks not complete yet are
     * cancelled and the threads are interrupted, so a task queued on the bound
     * never runs.
     */
    public void shutdownByHuygens() {
        shutdown = true;
        for (Future<?> task : tasks) {
            task.cancel(true);
        }
        delegate.shutdownNow();
    }

    @Override
    public void shutdown() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public List<Runnable> shutdownNow() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public boolean isShutdown() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public boolean isTerminated() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public void close() {
        throw new IllegalStateException("Use Huygens.shutdown(ManagedExecutorService) to stop the executor '" + name + "'");
    }

    @Override
    public ContextService getContextService() {
        return context;
    }

    @Override
    public CompletableFuture<Void> runAsync(Runnable runnable) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        track(future);
        try {
            execute(() -> {
                try {
                    runnable.run();
                    future.complete(null);
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
            throw e;
        }
        return future;
    }

    @Override
    public <U> CompletableFuture<U> supplyAsync(Supplier<U> supplier) {
        CompletableFuture<U> future = new CompletableFuture<>();
        track(future);
        try {
            execute(() -> {
                try {
                    future.complete(supplier.get());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
            throw e;
        }
        return future;
    }

    private void track(CompletableFuture<?> future) {
        tasks.add(future);
        future.whenComplete((value, error) -> tasks.remove(future));
    }

    @Override
    public <U> CompletableFuture<U> completedFuture(U value) {
        return CompletableFuture.completedFuture(value);
    }

    @Override
    public <U> CompletionStage<U> completedStage(U value) {
        return CompletableFuture.completedFuture(value);
    }

    @Override
    public <U> CompletableFuture<U> failedFuture(Throwable ex) {
        return CompletableFuture.failedFuture(ex);
    }

    @Override
    public <U> CompletionStage<U> failedStage(Throwable ex) {
        return CompletableFuture.failedFuture(ex);
    }

    @Override
    public <T> CompletableFuture<T> copy(CompletableFuture<T> stage) {
        return stage.copy();
    }

    @Override
    public <T> CompletionStage<T> copy(CompletionStage<T> stage) {
        CompletableFuture<T> copy = new CompletableFuture<>();
        stage.whenComplete((value, error) -> {
            if (error != null) {
                copy.completeExceptionally(error);
            } else {
                copy.complete(value);
            }
        });
        return copy;
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
        return new CompletableFuture<>();
    }
}
