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
 * <p>Contextual proxies ({@link #createContextualProxy}) are created by the
 * {@link ContextualProxyFactory}: Class-File API generation first, JDK dynamic proxy as
 * the documented fallback (maintainer decision, 2026-12-25).
 */
public final class HuygensContextService implements ContextService {

    private final HuygensManagedExecutorService executor;
    private final ContextCapture contextCapture;
    private final Map<String, ContextTreatment> treatments;
    private final ContextualProxyFactory proxyFactory;

    HuygensContextService(HuygensManagedExecutorService executor, ContextCapture contextCapture) {
        this(executor, contextCapture, Map.of());
    }

    /**
     * A context service whose captures honor per-type treatments (PLAN.md H4,
     * {@code @ContextServiceDefinition}'s propagated/cleared/unchanged).
     */
    public HuygensContextService(HuygensManagedExecutorService executor, ContextCapture contextCapture,
            Map<String, ContextTreatment> treatments) {
        this.executor = executor;
        this.contextCapture = contextCapture;
        this.treatments = Map.copyOf(treatments);
        this.proxyFactory = new ContextualProxyFactory(contextCapture, treatments);
    }

    private ContextCapture.CapturedContext capture() {
        return contextCapture.capture(Map.of(), treatments);
    }

    private static void runWith(ContextCapture.CapturedContext captured, Runnable action) {
        ContextCapture.Restorer restorer = captured.begin();
        try {
            action.run();
        } finally {
            restorer.endContext();
        }
    }

    private static <T> T applyWith(ContextCapture.CapturedContext captured, Supplier<T> action) {
        ContextCapture.Restorer restorer = captured.begin();
        try {
            return action.get();
        } finally {
            restorer.endContext();
        }
    }

    private static <T> T callWith(ContextCapture.CapturedContext captured, Callable<T> action) throws Exception {
        ContextCapture.Restorer restorer = captured.begin();
        try {
            return action.call();
        } finally {
            restorer.endContext();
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
        if (contextualProxy instanceof ContextualProxy proxy) {
            var props = proxy.executionProperties();
            return props == null ? null : Map.copyOf(props);
        }
        throw new IllegalArgumentException("not a contextual proxy created by this ContextService");
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T createContextualProxy(T instance, Class<T> intf) {
        return (T) proxyFactory.create(requireInstance(instance), null, intf);
    }

    @Override
    public Object createContextualProxy(Object instance, Class<?>... interfaces) {
        return proxyFactory.create(requireInstance(instance), null, interfaces);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T createContextualProxy(T instance, Map<String, String> executionProperties, Class<T> intf) {
        return (T) proxyFactory.create(requireInstance(instance), executionProperties, intf);
    }

    @Override
    public Object createContextualProxy(Object instance, Map<String, String> executionProperties,
            Class<?>... interfaces) {
        return proxyFactory.create(requireInstance(instance), executionProperties, interfaces);
    }

    /** The spec requires an {@link IllegalArgumentException}, not a {@link NullPointerException}. */
    private static Object requireInstance(Object instance) {
        if (instance == null) {
            throw new IllegalArgumentException("the contextual proxy instance cannot be null");
        }
        return instance;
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
