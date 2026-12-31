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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The {@link CompletableFuture} of Huygens: every dependent stage created from
 * it runs its action in the {@link ContextCapture} captured when this future
 * was created, on whatever thread that is. The {@code executor} is the default
 * asynchronous execution facility for the dependent stages created without an
 * explicit executor; it may be null, in which case the JDK default is used.
 * <p>
 * The dependent stages are {@link HuygensCompletableFuture} instances too, so
 * the capture propagates to every stage of the chain.
 */
public final class HuygensCompletableFuture<T> extends CompletableFuture<T> {

    private final Executor executor;
    private final ContextCapture capture;

    public HuygensCompletableFuture(Executor executor, ContextCapture capture) {
        this.executor = executor;
        this.capture = capture;
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
        return new HuygensCompletableFuture<>(executor, capture);
    }

    // --- context wrappers ----------------------------------------------------

    private <R> Function<T, R> contextual(Function<? super T, ? extends R> fn) {
        if (capture == null) {
            return fn::apply;
        }
        return t -> capture.get(() -> fn.apply(t));
    }

    private Consumer<T> contextual(Consumer<? super T> action) {
        if (capture == null) {
            return t -> action.accept(t);
        }
        return t -> capture.run(() -> action.accept(t));
    }

    private Runnable contextual(Runnable action) {
        if (capture == null) {
            return action;
        }
        return () -> capture.run(action);
    }

    private <U, R> BiFunction<T, U, R> contextual(BiFunction<? super T, ? super U, ? extends R> fn) {
        if (capture == null) {
            return (t, u) -> fn.apply(t, u);
        }
        return (t, u) -> capture.get(() -> fn.apply(t, u));
    }

    private <U> BiConsumer<T, U> contextual(BiConsumer<? super T, ? super U> action) {
        if (capture == null) {
            return (t, u) -> action.accept(t, u);
        }
        return (t, u) -> capture.run(() -> action.accept(t, u));
    }

    private <R> Supplier<R> contextual(Supplier<? extends R> supplier) {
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
        return capture == null ? super.exceptionally(fn)
                : super.exceptionally(t -> capture.get(() -> fn.apply(t)));
    }

    @Override
    public CompletableFuture<T> exceptionallyAsync(Function<Throwable, ? extends T> fn) {
        Function<Throwable, ? extends T> wrapped = capture == null ? fn : t -> capture.get(() -> fn.apply(t));
        Executor exec = defaultExecutor(null);
        return exec != null ? super.exceptionallyAsync(wrapped, exec) : super.exceptionallyAsync(wrapped);
    }

    @Override
    public CompletableFuture<T> exceptionallyAsync(Function<Throwable, ? extends T> fn, Executor executor) {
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
        return capture == null ? super.exceptionallyCompose(fn)
                : super.exceptionallyCompose(t -> capture.get(() -> fn.apply(t)));
    }

    @Override
    public CompletableFuture<T> exceptionallyComposeAsync(
            Function<Throwable, ? extends CompletionStage<T>> fn) {
        Function<Throwable, ? extends CompletionStage<T>> wrapped = capture == null ? fn
                : t -> capture.get(() -> fn.apply(t));
        Executor exec = defaultExecutor(null);
        return exec != null ? super.exceptionallyComposeAsync(wrapped, exec)
                : super.exceptionallyComposeAsync(wrapped);
    }

    @Override
    public CompletableFuture<T> exceptionallyComposeAsync(
            Function<Throwable, ? extends CompletionStage<T>> fn, Executor executor) {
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
