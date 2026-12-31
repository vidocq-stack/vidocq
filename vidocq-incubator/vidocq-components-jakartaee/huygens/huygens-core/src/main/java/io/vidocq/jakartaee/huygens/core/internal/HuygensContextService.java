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

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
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
 * The {@link ContextService} of Huygens. The thread context of the calling thread is
 * captured when a contextual object is created ({@link ContextCapture}), and applied
 * when the object runs, on whatever thread that is, following the
 * {@link ContextServiceSettings}: the propagated types are captured from the calling
 * thread, the cleared types get their empty context, the unchanged types are left
 * alone. The providers are the built-in {@link ApplicationContextProvider} and the
 * {@link ThreadContextProvider} services.
 */
public final class HuygensContextService implements ContextService {

    private final ContextServiceSettings settings;
    // The built-in providers first, then the services, in discovery order.
    private final List<ThreadContextProvider> providers;
    // The executor of the managed executor service this service belongs to,
    // or null for a plain context service. Used as the default executor of
    // the futures created by withContextCapture.
    private final Executor executor;

    public HuygensContextService(ContextServiceSettings settings) {
        this(settings, null);
    }

    private HuygensContextService(ContextServiceSettings settings, Executor executor) {
        this.settings = Objects.requireNonNull(settings);
        this.executor = executor;
        List<ThreadContextProvider> loaded = new ArrayList<>();
        loaded.add(new ApplicationContextProvider());
        ServiceLoader.load(ThreadContextProvider.class).forEach(loaded::add);
        this.providers = List.copyOf(loaded);
        checkKnownTypes();
    }

    /** A copy of this service that uses the given executor as its default executor. */
    HuygensContextService withExecutor(Executor executor) {
        return new HuygensContextService(settings, executor);
    }

    /**
     * Every type named in the settings must have a provider, except the built-in
     * identifiers: "Remaining" covers every type not named, and "Transaction" is a
     * well-known type that a container would provide.
     */
    private void checkKnownTypes() {
        Set<String> available = new HashSet<>();
        for (ThreadContextProvider provider : providers) {
            available.add(provider.getThreadContextType());
        }
        Set<String> named = new HashSet<>();
        named.addAll(settings.propagated());
        named.addAll(settings.cleared());
        named.addAll(settings.unchanged());
        named.remove(ContextServiceDefinition.ALL_REMAINING);
        named.remove(ContextServiceDefinition.TRANSACTION);
        for (String type : named) {
            if (!available.contains(type)) {
                throw new IllegalStateException("No thread context provider for the type '" + type
                        + "' named in the context service settings");
            }
        }
    }

    private ContextCapture capture() {
        return ContextCapture.capture(providers, settings);
    }

    /** The context of the calling thread, captured for a task or a future. */
    ContextCapture captureContext() {
        return capture();
    }

    // --- contextual objects --------------------------------------------------

    @Override
    public Runnable contextualRunnable(Runnable runnable) {
        Objects.requireNonNull(runnable);
        refuseIfContextual(runnable);
        return new ContextualRunnable(runnable, capture());
    }

    @Override
    public <V> Callable<V> contextualCallable(Callable<V> callable) {
        Objects.requireNonNull(callable);
        refuseIfContextual(callable);
        return new ContextualCallable<>(callable, capture());
    }

    @Override
    public <V> Supplier<V> contextualSupplier(Supplier<V> supplier) {
        Objects.requireNonNull(supplier);
        refuseIfContextual(supplier);
        return new ContextualSupplier<>(supplier, capture());
    }

    @Override
    public <T, R> Function<T, R> contextualFunction(Function<T, R> function) {
        Objects.requireNonNull(function);
        refuseIfContextual(function);
        return new ContextualFunction<>(function, capture());
    }

    @Override
    public <T, U, R> BiFunction<T, U, R> contextualFunction(BiFunction<T, U, R> function) {
        Objects.requireNonNull(function);
        refuseIfContextual(function);
        return new ContextualBiFunction<>(function, capture());
    }

    @Override
    public <T> Consumer<T> contextualConsumer(Consumer<T> consumer) {
        Objects.requireNonNull(consumer);
        refuseIfContextual(consumer);
        return new ContextualConsumer<>(consumer, capture());
    }

    @Override
    public <T, U> BiConsumer<T, U> contextualConsumer(BiConsumer<T, U> consumer) {
        Objects.requireNonNull(consumer);
        refuseIfContextual(consumer);
        return new ContextualBiConsumer<>(consumer, capture());
    }

    @Override
    public <T> Flow.Subscriber<T> contextualSubscriber(Flow.Subscriber<T> subscriber) {
        Objects.requireNonNull(subscriber);
        refuseIfContextual(subscriber);
        return new ContextualSubscriber<>(subscriber, capture());
    }

    @Override
    public <T, R> Flow.Processor<T, R> contextualProcessor(Flow.Processor<T, R> processor) {
        Objects.requireNonNull(processor);
        refuseIfContextual(processor);
        return new ContextualProcessor<>(processor, capture());
    }

    /**
     * An executor that runs each task on the thread from which execute is invoked,
     * with the context captured when this method was called.
     */
    @Override
    public Executor currentContextExecutor() {
        ContextCapture capture = capture();
        return command -> {
            Objects.requireNonNull(command);
            refuseIfContextual(command);
            capture.run(command);
        };
    }

    @Override
    public <T> CompletableFuture<T> withContextCapture(CompletableFuture<T> stage) {
        Objects.requireNonNull(stage);
        ContextCapture capture = capture();
        HuygensCompletableFuture<T> result = new HuygensCompletableFuture<>(executor, this);
        stage.whenComplete((value, error) -> capture.run(() -> {
            if (error != null) {
                result.completeExceptionally(error);
            } else {
                result.complete(value);
            }
        }));
        return result;
    }

    @Override
    public <T> CompletionStage<T> withContextCapture(CompletionStage<T> stage) {
        Objects.requireNonNull(stage);
        return withContextCapture(stage.toCompletableFuture());
    }

    // --- contextual proxies ---------------------------------------------------

    @Override
    public <T> T createContextualProxy(T instance, Class<T> intf) {
        Objects.requireNonNull(instance);
        Objects.requireNonNull(intf);
        return intf.cast(ContextualProxies.createProxy(providers, settings, instance, null, List.of(intf)));
    }

    @Override
    public Object createContextualProxy(Object instance, Class<?>... interfaces) {
        Objects.requireNonNull(instance);
        Objects.requireNonNull(interfaces);
        return ContextualProxies.createProxy(providers, settings, instance, null, List.of(interfaces));
    }

    @Override
    public <T> T createContextualProxy(T instance, Map<String, String> executionProperties, Class<T> intf) {
        Objects.requireNonNull(instance);
        Objects.requireNonNull(executionProperties);
        Objects.requireNonNull(intf);
        return intf.cast(ContextualProxies.createProxy(providers, settings, instance, executionProperties, List.of(intf)));
    }

    @Override
    public Object createContextualProxy(Object instance, Map<String, String> executionProperties, Class<?>... interfaces) {
        Objects.requireNonNull(instance);
        Objects.requireNonNull(executionProperties);
        Objects.requireNonNull(interfaces);
        return ContextualProxies.createProxy(providers, settings, instance, executionProperties, List.of(interfaces));
    }

    @Override
    public Map<String, String> getExecutionProperties(Object contextualProxy) {
        return ContextualProxies.getExecutionProperties(contextualProxy);
    }

    // --- internals -----------------------------------------------------------

    private static void refuseIfContextual(Object object) {
        if (object instanceof Contextual) {
            throw new IllegalArgumentException("Already a contextual object: " + object);
        }
    }

    /** Marker of the contextual objects created by this service. */
    interface Contextual {
    }

    /**
     * Wraps a task for the executor of {@link HuygensExecutor}: an already
     * contextual task keeps the context it carries.
     */
    Runnable propagate(Runnable task) {
        return task instanceof Contextual ? task : contextualRunnable(task);
    }

    private static final class ContextualRunnable implements Runnable, Contextual {
        private final Runnable delegate;
        private final ContextCapture capture;

        private ContextualRunnable(Runnable delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public void run() {
            capture.run(delegate);
        }
    }

    private static final class ContextualCallable<V> implements Callable<V>, Contextual {
        private final Callable<V> delegate;
        private final ContextCapture capture;

        private ContextualCallable(Callable<V> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public V call() throws Exception {
            return capture.call(delegate);
        }
    }

    private static final class ContextualSupplier<V> implements Supplier<V>, Contextual {
        private final Supplier<V> delegate;
        private final ContextCapture capture;

        private ContextualSupplier(Supplier<V> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public V get() {
            return capture.get(delegate);
        }
    }

    private static final class ContextualFunction<T, R> implements Function<T, R>, Contextual {
        private final Function<T, R> delegate;
        private final ContextCapture capture;

        private ContextualFunction(Function<T, R> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public R apply(T t) {
            return capture.get(() -> delegate.apply(t));
        }
    }

    private static final class ContextualBiFunction<T, U, R> implements BiFunction<T, U, R>, Contextual {
        private final BiFunction<T, U, R> delegate;
        private final ContextCapture capture;

        private ContextualBiFunction(BiFunction<T, U, R> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public R apply(T t, U u) {
            return capture.get(() -> delegate.apply(t, u));
        }
    }

    private static final class ContextualConsumer<T> implements Consumer<T>, Contextual {
        private final Consumer<T> delegate;
        private final ContextCapture capture;

        private ContextualConsumer(Consumer<T> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public void accept(T t) {
            capture.run(() -> delegate.accept(t));
        }
    }

    private static final class ContextualBiConsumer<T, U> implements BiConsumer<T, U>, Contextual {
        private final BiConsumer<T, U> delegate;
        private final ContextCapture capture;

        private ContextualBiConsumer(BiConsumer<T, U> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public void accept(T t, U u) {
            capture.run(() -> delegate.accept(t, u));
        }
    }

    private static final class ContextualSubscriber<T> implements Flow.Subscriber<T>, Contextual {
        private final Flow.Subscriber<T> delegate;
        private final ContextCapture capture;

        private ContextualSubscriber(Flow.Subscriber<T> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            capture.run(() -> delegate.onSubscribe(subscription));
        }

        @Override
        public void onNext(T item) {
            capture.run(() -> delegate.onNext(item));
        }

        @Override
        public void onError(Throwable throwable) {
            capture.run(() -> delegate.onError(throwable));
        }

        @Override
        public void onComplete() {
            capture.run(delegate::onComplete);
        }
    }

    private static final class ContextualProcessor<T, R> implements Flow.Processor<T, R>, Contextual {
        private final Flow.Processor<T, R> delegate;
        private final ContextCapture capture;

        private ContextualProcessor(Flow.Processor<T, R> delegate, ContextCapture capture) {
            this.delegate = delegate;
            this.capture = capture;
        }

        @Override
        public void subscribe(Flow.Subscriber<? super R> subscriber) {
            capture.run(() -> delegate.subscribe(subscriber));
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            capture.run(() -> delegate.onSubscribe(subscription));
        }

        @Override
        public void onNext(T item) {
            capture.run(() -> delegate.onNext(item));
        }

        @Override
        public void onError(Throwable throwable) {
            capture.run(() -> delegate.onError(throwable));
        }

        @Override
        public void onComplete() {
            capture.run(delegate::onComplete);
        }
    }
}
