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
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * H2 (PLAN.md): the {@link ContextService}. Contextual wrappers capture the context of
 * the thread that creates them and apply it around each invocation, restoring the
 * previous context afterwards. {@link #currentContextExecutor()} captures once and runs
 * tasks on the calling thread under that capture.
 *
 * <p>{@link #createContextualProxy} is deliberately not implemented yet: it needs
 * runtime proxies for arbitrary application interfaces, and the ecosystem rule is "no
 * dynamic proxies". The open decision (Class-File API runtime generation vs a
 * documented exception) is recorded in PLAN.md.
 */
public final class HuygensContextService implements ContextService {

    private static final String PROXY_NOT_IMPLEMENTED =
            "createContextualProxy is not implemented yet: runtime proxies for arbitrary "
                    + "application interfaces conflict with the ecosystem 'no dynamic proxies' rule — "
                    + "see the open decision in PLAN.md";

    private final HuygensManagedExecutorService executor;
    private final ContextCapture contextCapture;

    HuygensContextService(HuygensManagedExecutorService executor, ContextCapture contextCapture) {
        this.executor = executor;
        this.contextCapture = contextCapture;
    }

    private ContextCapture.CapturedContext capture() {
        return contextCapture.capture();
    }

    private static void runWith(ContextCapture.CapturedContext captured, Runnable action) {
        ContextCapture.Restorer restorer = captured.begin();
        try {
            action.run();
        } finally {
            restorer.end();
        }
    }

    private static <T> T applyWith(ContextCapture.CapturedContext captured, Supplier<T> action) {
        ContextCapture.Restorer restorer = captured.begin();
        try {
            return action.get();
        } finally {
            restorer.end();
        }
    }

    private static <T> T callWith(ContextCapture.CapturedContext captured, Callable<T> action) throws Exception {
        ContextCapture.Restorer restorer = captured.begin();
        try {
            return action.call();
        } finally {
            restorer.end();
        }
    }

    @Override
    public Runnable contextualRunnable(Runnable runnable) {
        ContextCapture.CapturedContext captured = capture();
        return (ContextualRunnable) () -> runWith(captured, runnable);
    }

    @Override
    public <R> Callable<R> contextualCallable(Callable<R> callable) {
        ContextCapture.CapturedContext captured = capture();
        return (ContextualCallable<R>) () -> callWith(captured, callable);
    }

    @Override
    public <R> Supplier<R> contextualSupplier(Supplier<R> supplier) {
        ContextCapture.CapturedContext captured = capture();
        return (ContextualSupplier<R>) () -> applyWith(captured, supplier);
    }

    @Override
    public <T> Consumer<T> contextualConsumer(Consumer<T> consumer) {
        ContextCapture.CapturedContext captured = capture();
        return (ContextualConsumer<T>) t -> runWith(captured, () -> consumer.accept(t));
    }

    @Override
    public <T, U> BiConsumer<T, U> contextualConsumer(BiConsumer<T, U> consumer) {
        ContextCapture.CapturedContext captured = capture();
        return (ContextualBiConsumer<T, U>) (t, u) -> runWith(captured, () -> consumer.accept(t, u));
    }

    @Override
    public <T, R> Function<T, R> contextualFunction(Function<T, R> function) {
        ContextCapture.CapturedContext captured = capture();
        return (ContextualFunction<T, R>) t -> applyWith(captured, () -> function.apply(t));
    }

    @Override
    public <T, U, R> BiFunction<T, U, R> contextualFunction(BiFunction<T, U, R> function) {
        ContextCapture.CapturedContext captured = capture();
        return (ContextualBiFunction<T, U, R>) (t, u) -> applyWith(captured, () -> function.apply(t, u));
    }

    @Override
    public <T> Flow.Subscriber<T> contextualSubscriber(Flow.Subscriber<T> subscriber) {
        return new ContextualSubscriberImpl<>(subscriber, capture());
    }

    @Override
    public <T, R> Flow.Processor<T, R> contextualProcessor(Flow.Processor<T, R> processor) {
        return new ContextualProcessorImpl<>(processor, capture());
    }

    @Override
    public Executor currentContextExecutor() {
        ContextCapture.CapturedContext captured = capture();
        return command -> {
            if (command instanceof ContextualTask) {
                throw new IllegalArgumentException("an already-contextualized Runnable cannot be submitted");
            }
            runWith(captured, command);
        };
    }

    @Override
    public <T> CompletableFuture<T> withContextCapture(CompletableFuture<T> stage) {
        CompletableFuture<T> copy = executor.newManagedFuture();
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
    public <T> CompletionStage<T> withContextCapture(CompletionStage<T> stage) {
        return withContextCapture(stage.toCompletableFuture());
    }

    @Override
    public Map<String, String> getExecutionProperties(Object contextualProxy) {
        // No proxy is created by this service yet (see class javadoc), so no object is
        // a valid contextual proxy — the javadoc mandates IllegalArgumentException.
        throw new IllegalArgumentException("not a contextual proxy created by this ContextService");
    }

    @Override
    public <T> T createContextualProxy(T instance, Class<T> intf) {
        throw new UnsupportedOperationException(PROXY_NOT_IMPLEMENTED);
    }

    @Override
    public Object createContextualProxy(Object instance, Class<?>... interfaces) {
        throw new UnsupportedOperationException(PROXY_NOT_IMPLEMENTED);
    }

    @Override
    public <T> T createContextualProxy(T instance, Map<String, String> executionProperties, Class<T> intf) {
        throw new UnsupportedOperationException(PROXY_NOT_IMPLEMENTED);
    }

    @Override
    public Object createContextualProxy(Object instance, Map<String, String> executionProperties,
            Class<?>... interfaces) {
        throw new UnsupportedOperationException(PROXY_NOT_IMPLEMENTED);
    }

    private static final class ContextualSubscriberImpl<T> implements ContextualSubscriber<T> {

        private final Flow.Subscriber<T> delegate;
        private final ContextCapture.CapturedContext captured;

        private ContextualSubscriberImpl(Flow.Subscriber<T> delegate, ContextCapture.CapturedContext captured) {
            this.delegate = delegate;
            this.captured = captured;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            runWith(captured, () -> delegate.onSubscribe(subscription));
        }

        @Override
        public void onNext(T item) {
            runWith(captured, () -> delegate.onNext(item));
        }

        @Override
        public void onError(Throwable throwable) {
            runWith(captured, () -> delegate.onError(throwable));
        }

        @Override
        public void onComplete() {
            runWith(captured, delegate::onComplete);
        }
    }

    private static final class ContextualProcessorImpl<T, R> implements ContextualProcessor<T, R> {

        private final Flow.Processor<T, R> delegate;
        private final ContextCapture.CapturedContext captured;

        private ContextualProcessorImpl(Flow.Processor<T, R> delegate, ContextCapture.CapturedContext captured) {
            this.delegate = delegate;
            this.captured = captured;
        }

        @Override
        public void subscribe(Flow.Subscriber<? super R> subscriber) {
            runWith(captured, () -> delegate.subscribe(subscriber));
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            runWith(captured, () -> delegate.onSubscribe(subscription));
        }

        @Override
        public void onNext(T item) {
            runWith(captured, () -> delegate.onNext(item));
        }

        @Override
        public void onError(Throwable throwable) {
            runWith(captured, () -> delegate.onError(throwable));
        }

        @Override
        public void onComplete() {
            runWith(captured, delegate::onComplete);
        }
    }
}
