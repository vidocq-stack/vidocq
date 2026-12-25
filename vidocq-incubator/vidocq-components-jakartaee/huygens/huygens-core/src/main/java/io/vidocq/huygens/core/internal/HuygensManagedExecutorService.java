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

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * H1 (PLAN.md): a {@link ManagedExecutorService} whose tasks run on virtual threads
 * (decision D4: {@link Executors#newVirtualThreadPerTaskExecutor()}, no platform-thread
 * pool). The {@link ExecutorService} contract is delegated to the JDK executor, which
 * keeps the lifecycle semantics (shutdown, awaitTermination, invokeAll/invokeAny
 * timeouts, rejection after shutdown) exactly those of the JDK.
 *
 * <p>The completion-stage factory methods return futures whose default asynchronous
 * execution facility is this executor ({@link CompletableFuture#defaultExecutor()}),
 * as the spec javadoc requires. Thread context capture at submission and
 * {@link ContextService} are milestone H2; {@link #getContextService()} says so
 * explicitly rather than returning a half-working object.
 */
public final class HuygensManagedExecutorService implements ManagedExecutorService {

    private final ExecutorService delegate;

    public HuygensManagedExecutorService() {
        this(Executors.newVirtualThreadPerTaskExecutor());
    }

    HuygensManagedExecutorService(ExecutorService delegate) {
        this.delegate = delegate;
    }

    // --- ExecutorService contract, delegated to the JDK executor -------------------

    @Override
    public void execute(Runnable command) {
        delegate.execute(command);
    }

    @Override
    public void shutdown() {
        delegate.shutdown();
    }

    @Override
    public List<Runnable> shutdownNow() {
        return delegate.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
        return delegate.isShutdown();
    }

    @Override
    public boolean isTerminated() {
        return delegate.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.awaitTermination(timeout, unit);
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
        return delegate.submit(task);
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
        return delegate.submit(task, result);
    }

    @Override
    public Future<?> submit(Runnable task) {
        return delegate.submit(task);
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) throws InterruptedException {
        return delegate.invokeAll(tasks);
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException {
        return delegate.invokeAll(tasks, timeout, unit);
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks) throws InterruptedException,
            ExecutionException {
        return delegate.invokeAny(tasks);
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return delegate.invokeAny(tasks, timeout, unit);
    }

    @Override
    public void close() {
        delegate.close();
    }

    // --- ManagedExecutorService: completion-stage factory methods -------------------

    @Override
    public <U> CompletableFuture<U> completedFuture(U value) {
        ManagedCompletableFuture<U> future = new ManagedCompletableFuture<>(this);
        future.complete(value);
        return future;
    }

    @Override
    public <U> CompletionStage<U> completedStage(U value) {
        return completedFuture(value);
    }

    @Override
    public <U> CompletableFuture<U> failedFuture(Throwable ex) {
        ManagedCompletableFuture<U> future = new ManagedCompletableFuture<>(this);
        future.completeExceptionally(ex);
        return future;
    }

    @Override
    public <U> CompletionStage<U> failedStage(Throwable ex) {
        return failedFuture(ex);
    }

    @Override
    public <T> CompletableFuture<T> copy(CompletableFuture<T> stage) {
        ManagedCompletableFuture<T> copy = new ManagedCompletableFuture<>(this);
        stage.whenComplete((value, error) -> {
            if (error == null) {
                copy.complete(value);
            } else {
                copy.completeExceptionally(error);
            }
        });
        return copy;
    }

    @Override
    public <T> CompletionStage<T> copy(CompletionStage<T> stage) {
        return copy(stage.toCompletableFuture());
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
        return new ManagedCompletableFuture<>(this);
    }

    @Override
    public CompletableFuture<Void> runAsync(Runnable runnable) {
        ManagedCompletableFuture<Void> future = new ManagedCompletableFuture<>(this);
        future.completeAsync(() -> {
            runnable.run();
            return null;
        }, this);
        return future;
    }

    @Override
    public <U> CompletableFuture<U> supplyAsync(Supplier<U> supplier) {
        ManagedCompletableFuture<U> future = new ManagedCompletableFuture<>(this);
        future.completeAsync(supplier, this);
        return future;
    }

    @Override
    public ContextService getContextService() {
        // Milestone H2 (PLAN.md): ContextService and the thread-context SPI.
        throw new UnsupportedOperationException(
                "ContextService is milestone H2 — see PLAN.md");
    }

    /**
     * A {@link CompletableFuture} whose default asynchronous execution facility is the
     * managed executor that created it, so every dependent stage created without an
     * explicit executor runs on this executor (spec javadoc of
     * {@link ManagedExecutorService#completedFuture(Object)}).
     */
    private static final class ManagedCompletableFuture<T> extends CompletableFuture<T> {

        private final Executor executor;

        private ManagedCompletableFuture(Executor executor) {
            this.executor = executor;
        }

        @Override
        public Executor defaultExecutor() {
            return executor;
        }

        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() {
            return new ManagedCompletableFuture<>(executor);
        }
    }
}
