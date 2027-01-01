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

import jakarta.enterprise.concurrent.ManagedTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The {@link CompletableFuture} of Huygens: every dependent stage created from
 * it runs its action in the {@link ContextCapture} captured from the thread that
 * creates the stage, with the settings of the {@link HuygensContextService}. The
 * {@code executor} is the default asynchronous execution facility for the
 * dependent stages created without an explicit executor; it may be null, in which
 * case the JDK default is used.
 * <p>
 * The dependent stages are {@link HuygensCompletableFuture} instances too, so
 * each stage of the chain captures its own context when it is created.
 */
public final class HuygensCompletableFuture<T> extends CompletableFuture<T> {

    private final Executor executor;
    private final HuygensContextService contextService;

    public HuygensCompletableFuture(Executor executor, HuygensContextService contextService) {
        this.executor = executor;
        this.contextService = contextService;
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
        return new HuygensCompletableFuture<>(executor, contextService);
    }

    @Override
    public CompletionStage<T> minimalCompletionStage() {
        return new HuygensMinimalStage<>(this);
    }

    // --- waiting without the permit of the executor's bound -------------------

    /**
     * Waits for the result without holding a permit of the executor's bound while
     * the stage is not complete yet: a task that blocks on this stage of its own
     * executor must give its permit back while it waits (see
     * {@link HuygensExecutor#awaiting(HuygensExecutor.Blocking)}), or a bounded
     * executor deadlocks.
     */
    @Override
    public T join() {
        if (!isDone() && executor instanceof HuygensExecutor huygens) {
            return huygens.<T, RuntimeException>awaiting(this::joinUnwrapped);
        }
        return joinUnwrapped();
    }

    @Override
    public T get() throws InterruptedException, ExecutionException {
        if (!isDone() && executor instanceof HuygensExecutor huygens) {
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
    public T get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (!isDone() && executor instanceof HuygensExecutor huygens) {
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

    private T joinUnwrapped() {
        return super.join();
    }

    private T getUnwrapped() throws InterruptedException, ExecutionException {
        return super.get();
    }

    private T getTimedUnwrapped(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return super.get(timeout, unit);
    }

    // --- context wrappers ----------------------------------------------------

    /**
     * Refuses an action that implements {@link ManagedTask}: a completion stage
     * backed by a {@link jakarta.enterprise.concurrent.ManagedExecutorService}
     * must raise {@link IllegalArgumentException} when supplied with one, because
     * the lifecycle of a managed task belongs to the container. Called by every
     * {@code contextual} wrapper below and by the inline {@code exceptionally*}
     * and {@code exceptionallyCompose*} methods, so that every method taking an
     * action refuses it at the call.
     */
    private static void refuseManagedTask(Object action) {
        if (action instanceof ManagedTask) {
            throw new IllegalArgumentException(
                    "A completion stage backed by a ManagedExecutorService must not be supplied with a ManagedTask action");
        }
    }

    private ContextCapture capture() {
        return contextService != null ? contextService.captureContext() : null;
    }

    private <R> Function<T, R> contextual(Function<? super T, ? extends R> fn) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        if (capture == null) {
            return fn::apply;
        }
        return t -> capture.get(() -> fn.apply(t));
    }

    private Consumer<T> contextual(Consumer<? super T> action) {
        refuseManagedTask(action);
        ContextCapture capture = capture();
        if (capture == null) {
            return t -> action.accept(t);
        }
        return t -> capture.run(() -> action.accept(t));
    }

    private Runnable contextual(Runnable action) {
        refuseManagedTask(action);
        ContextCapture capture = capture();
        if (capture == null) {
            return action;
        }
        return () -> capture.run(action);
    }

    private <U, R> BiFunction<T, U, R> contextual(BiFunction<? super T, ? super U, ? extends R> fn) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        if (capture == null) {
            return (t, u) -> fn.apply(t, u);
        }
        return (t, u) -> capture.get(() -> fn.apply(t, u));
    }

    private <U> BiConsumer<T, U> contextual(BiConsumer<? super T, ? super U> action) {
        refuseManagedTask(action);
        ContextCapture capture = capture();
        if (capture == null) {
            return (t, u) -> action.accept(t, u);
        }
        return (t, u) -> capture.run(() -> action.accept(t, u));
    }

    private <R> Supplier<R> contextual(Supplier<? extends R> supplier) {
        refuseManagedTask(supplier);
        ContextCapture capture = capture();
        if (capture == null) {
            return supplier::get;
        }
        return () -> capture.get(supplier);
    }

    private Executor defaultExecutor(Executor explicit) {
        return explicit != null ? explicit : executor;
    }

    // --- dependent stages ----------------------------------------------------

    @Override
    public <U> CompletableFuture<U> thenApply(Function<? super T, ? extends U> fn) {
        return super.thenApply(contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> thenApplyAsync(Function<? super T, ? extends U> fn) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.thenApplyAsync(contextual(fn), exec) : super.thenApplyAsync(contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> thenApplyAsync(Function<? super T, ? extends U> fn, Executor executor) {
        return super.thenApplyAsync(contextual(fn), executor);
    }

    @Override
    public CompletableFuture<Void> thenAccept(Consumer<? super T> action) {
        return super.thenAccept(contextual(action));
    }

    @Override
    public CompletableFuture<Void> thenAcceptAsync(Consumer<? super T> action) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.thenAcceptAsync(contextual(action), exec) : super.thenAcceptAsync(contextual(action));
    }

    @Override
    public CompletableFuture<Void> thenAcceptAsync(Consumer<? super T> action, Executor executor) {
        return super.thenAcceptAsync(contextual(action), executor);
    }

    @Override
    public CompletableFuture<Void> thenRun(Runnable action) {
        return super.thenRun(contextual(action));
    }

    @Override
    public CompletableFuture<Void> thenRunAsync(Runnable action) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.thenRunAsync(contextual(action), exec) : super.thenRunAsync(contextual(action));
    }

    @Override
    public CompletableFuture<Void> thenRunAsync(Runnable action, Executor executor) {
        return super.thenRunAsync(contextual(action), executor);
    }

    @Override
    public <U> CompletableFuture<U> thenCompose(Function<? super T, ? extends CompletionStage<U>> fn) {
        return super.thenCompose(contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> thenComposeAsync(Function<? super T, ? extends CompletionStage<U>> fn) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.thenComposeAsync(contextual(fn), exec) : super.thenComposeAsync(contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> thenComposeAsync(
            Function<? super T, ? extends CompletionStage<U>> fn, Executor executor) {
        return super.thenComposeAsync(contextual(fn), executor);
    }

    @Override
    public <U> CompletableFuture<U> handle(BiFunction<? super T, Throwable, ? extends U> fn) {
        return super.handle(contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> handleAsync(BiFunction<? super T, Throwable, ? extends U> fn) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.handleAsync(contextual(fn), exec) : super.handleAsync(contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> handleAsync(
            BiFunction<? super T, Throwable, ? extends U> fn, Executor executor) {
        return super.handleAsync(contextual(fn), executor);
    }

    @Override
    public CompletableFuture<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
        return super.whenComplete(contextual(action));
    }

    @Override
    public CompletableFuture<T> whenCompleteAsync(BiConsumer<? super T, ? super Throwable> action) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.whenCompleteAsync(contextual(action), exec)
                : super.whenCompleteAsync(contextual(action));
    }

    @Override
    public CompletableFuture<T> whenCompleteAsync(
            BiConsumer<? super T, ? super Throwable> action, Executor executor) {
        return super.whenCompleteAsync(contextual(action), executor);
    }

    @Override
    public CompletableFuture<T> exceptionally(Function<Throwable, ? extends T> fn) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        return capture == null ? super.exceptionally(fn)
                : super.exceptionally(t -> capture.get(() -> fn.apply(t)));
    }

    @Override
    public CompletableFuture<T> exceptionallyAsync(Function<Throwable, ? extends T> fn) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        Function<Throwable, ? extends T> wrapped = capture == null ? fn : t -> capture.get(() -> fn.apply(t));
        Executor exec = defaultExecutor(null);
        return exec != null ? super.exceptionallyAsync(wrapped, exec) : super.exceptionallyAsync(wrapped);
    }

    @Override
    public CompletableFuture<T> exceptionallyAsync(Function<Throwable, ? extends T> fn, Executor executor) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        return capture == null ? super.exceptionallyAsync(fn, executor)
                : super.exceptionallyAsync(t -> capture.get(() -> fn.apply(t)), executor);
    }

    // --- combined and either stages ------------------------------------------

    @Override
    public <U, V> CompletableFuture<V> thenCombine(CompletionStage<? extends U> other,
            BiFunction<? super T, ? super U, ? extends V> fn) {
        return super.thenCombine(other, contextual(fn));
    }

    @Override
    public <U, V> CompletableFuture<V> thenCombineAsync(CompletionStage<? extends U> other,
            BiFunction<? super T, ? super U, ? extends V> fn) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.thenCombineAsync(other, contextual(fn), exec)
                : super.thenCombineAsync(other, contextual(fn));
    }

    @Override
    public <U, V> CompletableFuture<V> thenCombineAsync(CompletionStage<? extends U> other,
            BiFunction<? super T, ? super U, ? extends V> fn, Executor executor) {
        return super.thenCombineAsync(other, contextual(fn), executor);
    }

    @Override
    public <U> CompletableFuture<Void> thenAcceptBoth(CompletionStage<? extends U> other,
            BiConsumer<? super T, ? super U> action) {
        return super.thenAcceptBoth(other, contextual(action));
    }

    @Override
    public <U> CompletableFuture<Void> thenAcceptBothAsync(CompletionStage<? extends U> other,
            BiConsumer<? super T, ? super U> action) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.thenAcceptBothAsync(other, contextual(action), exec)
                : super.thenAcceptBothAsync(other, contextual(action));
    }

    @Override
    public <U> CompletableFuture<Void> thenAcceptBothAsync(CompletionStage<? extends U> other,
            BiConsumer<? super T, ? super U> action, Executor executor) {
        return super.thenAcceptBothAsync(other, contextual(action), executor);
    }

    @Override
    public CompletableFuture<Void> runAfterBoth(CompletionStage<?> other, Runnable action) {
        return super.runAfterBoth(other, contextual(action));
    }

    @Override
    public CompletableFuture<Void> runAfterBothAsync(CompletionStage<?> other, Runnable action) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.runAfterBothAsync(other, contextual(action), exec)
                : super.runAfterBothAsync(other, contextual(action));
    }

    @Override
    public CompletableFuture<Void> runAfterBothAsync(CompletionStage<?> other, Runnable action, Executor executor) {
        return super.runAfterBothAsync(other, contextual(action), executor);
    }

    @Override
    public <U> CompletableFuture<U> applyToEither(CompletionStage<? extends T> other,
            Function<? super T, U> fn) {
        return super.applyToEither(other, contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> applyToEitherAsync(CompletionStage<? extends T> other,
            Function<? super T, U> fn) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.applyToEitherAsync(other, contextual(fn), exec)
                : super.applyToEitherAsync(other, contextual(fn));
    }

    @Override
    public <U> CompletableFuture<U> applyToEitherAsync(CompletionStage<? extends T> other,
            Function<? super T, U> fn, Executor executor) {
        return super.applyToEitherAsync(other, contextual(fn), executor);
    }

    @Override
    public CompletableFuture<Void> acceptEither(CompletionStage<? extends T> other,
            Consumer<? super T> action) {
        return super.acceptEither(other, contextual(action));
    }

    @Override
    public CompletableFuture<Void> acceptEitherAsync(CompletionStage<? extends T> other,
            Consumer<? super T> action) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.acceptEitherAsync(other, contextual(action), exec)
                : super.acceptEitherAsync(other, contextual(action));
    }

    @Override
    public CompletableFuture<Void> acceptEitherAsync(CompletionStage<? extends T> other,
            Consumer<? super T> action, Executor executor) {
        return super.acceptEitherAsync(other, contextual(action), executor);
    }

    @Override
    public CompletableFuture<Void> runAfterEither(CompletionStage<?> other, Runnable action) {
        return super.runAfterEither(other, contextual(action));
    }

    @Override
    public CompletableFuture<Void> runAfterEitherAsync(CompletionStage<?> other, Runnable action) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.runAfterEitherAsync(other, contextual(action), exec)
                : super.runAfterEitherAsync(other, contextual(action));
    }

    @Override
    public CompletableFuture<Void> runAfterEitherAsync(CompletionStage<?> other, Runnable action, Executor executor) {
        return super.runAfterEitherAsync(other, contextual(action), executor);
    }

    @Override
    public CompletableFuture<T> exceptionallyCompose(
            Function<Throwable, ? extends CompletionStage<T>> fn) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        return capture == null ? super.exceptionallyCompose(fn)
                : super.exceptionallyCompose(t -> capture.get(() -> fn.apply(t)));
    }

    @Override
    public CompletableFuture<T> exceptionallyComposeAsync(
            Function<Throwable, ? extends CompletionStage<T>> fn) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        Function<Throwable, ? extends CompletionStage<T>> wrapped = capture == null ? fn
                : t -> capture.get(() -> fn.apply(t));
        Executor exec = defaultExecutor(null);
        return exec != null ? super.exceptionallyComposeAsync(wrapped, exec)
                : super.exceptionallyComposeAsync(wrapped);
    }

    @Override
    public CompletableFuture<T> exceptionallyComposeAsync(
            Function<Throwable, ? extends CompletionStage<T>> fn, Executor executor) {
        refuseManagedTask(fn);
        ContextCapture capture = capture();
        return capture == null ? super.exceptionallyComposeAsync(fn, executor)
                : super.exceptionallyComposeAsync(t -> capture.get(() -> fn.apply(t)), executor);
    }

    // --- asynchronous completion ---------------------------------------------

    @Override
    public CompletableFuture<T> completeAsync(Supplier<? extends T> supplier) {
        Executor exec = defaultExecutor(null);
        return exec != null ? super.completeAsync(contextual(supplier), exec) : super.completeAsync(contextual(supplier));
    }

    @Override
    public CompletableFuture<T> completeAsync(Supplier<? extends T> supplier, Executor executor) {
        return super.completeAsync(contextual(supplier), executor);
    }
}
