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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * H2 (PLAN.md): {@code ContextService} — contextual wrappers capture at creation and
 * apply around each invocation; {@code currentContextExecutor} runs on the calling
 * thread under the captured context; {@code withContextCapture} makes dependent
 * stages capture at their own creation.
 */
class HuygensContextServiceTest {

    private static final long TIMEOUT_SECONDS = 5;

    private static HuygensManagedExecutorService executorWith(RecordingThreadContextProvider provider) {
        return new HuygensManagedExecutorService(ContextCapture.of(List.of(provider)));
    }

    @Test
    void contextualRunnableCapturesAtCreationAndAppliesAtRun() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var seen = new AtomicReference<String>();
            var contextual = service.contextualRunnable(() -> seen.set(provider.state.get()));
            provider.state.set("bob");
            var thread = new Thread(contextual);
            thread.start();
            thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            assertEquals("alice", seen.get(), "the action runs under the context captured at creation");
            assertEquals("bob", provider.state.get(), "the creating thread is left untouched");
        }
    }

    @Test
    void contextualCallableAndSupplierCaptureAtCreation() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var callable = service.contextualCallable(provider.state::get);
            var supplier = service.contextualSupplier(provider.state::get);
            provider.state.set("bob");
            assertEquals("alice", callable.call());
            assertEquals("alice", supplier.get());
        }
    }

    @Test
    void contextualConsumersAndFunctionsCaptureAtCreation() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var seen = new AtomicReference<String>();
            var consumer = service.contextualConsumer((String s) -> seen.set(provider.state.get() + ":" + s));
            var function = service.contextualFunction((String s) -> provider.state.get() + ":" + s);
            var biConsumer = service.contextualConsumer((String a, String b) -> seen.set(provider.state.get()));
            var biFunction = service.contextualFunction((String a, String b) -> provider.state.get());
            provider.state.set("bob");
            consumer.accept("x");
            assertEquals("alice:x", seen.get());
            assertEquals("alice:x", function.apply("x"));
            biConsumer.accept("x", "y");
            assertEquals("alice", seen.get());
            assertEquals("alice", biFunction.apply("x", "y"));
        }
    }

    @Test
    void thePreviousContextIsRestoredAfterEachInvocation() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var contextual = service.contextualRunnable(() -> {
                assertEquals("alice", provider.state.get());
                provider.state.set("mutated");
            });
            provider.state.set("bob");
            contextual.run();
            assertEquals("bob", provider.state.get(), "the previous context is restored after the run");
        }
    }

    @Test
    void currentContextExecutorRunsOnTheCallingThreadUnderTheCapturedContext() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var snapshot = service.currentContextExecutor();
            provider.state.set("bob");
            var caller = Thread.currentThread();
            var seenThread = new AtomicReference<Thread>();
            var seenState = new AtomicReference<String>();
            snapshot.execute(() -> {
                seenThread.set(Thread.currentThread());
                seenState.set(provider.state.get());
            });
            assertSame(caller, seenThread.get(), "currentContextExecutor runs on the calling thread");
            assertEquals("alice", seenState.get());
            assertEquals("bob", provider.state.get(), "the previous context is restored afterwards");
        }
    }

    @Test
    void currentContextExecutorRejectsAlreadyContextualizedRunnables() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var snapshot = service.currentContextExecutor();
            var contextual = service.contextualRunnable(() -> {
            });
            assertThrows(IllegalArgumentException.class, () -> snapshot.execute(contextual));
        }
    }

    @Test
    void contextualSubscriberAppliesTheCapturedContextAroundEachCallback() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var seen = new AtomicReference<String>();
            var subscriber = service.contextualSubscriber(new Flow.Subscriber<String>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    seen.set(provider.state.get());
                }

                @Override
                public void onNext(String item) {
                    seen.set(provider.state.get());
                }

                @Override
                public void onError(Throwable throwable) {
                    seen.set(provider.state.get());
                }

                @Override
                public void onComplete() {
                    seen.set(provider.state.get());
                }
            });
            provider.state.set("bob");
            subscriber.onSubscribe(null);
            assertEquals("alice", seen.get());
            subscriber.onNext("item");
            assertEquals("alice", seen.get());
            subscriber.onError(new IllegalStateException("expected"));
            assertEquals("alice", seen.get());
            subscriber.onComplete();
            assertEquals("alice", seen.get());
            assertEquals("bob", provider.state.get(), "the calling thread is left untouched");
        }
    }

    @Test
    void withContextCaptureMakesDependentStagesCaptureAtTheirOwnCreation() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var source = new CompletableFuture<String>();
            provider.state.set("alice");
            var captured = service.withContextCapture(source);
            // the dependent stage is created now, under "alice”…
            var dependent = captured.thenApplyAsync(s -> provider.state.get() + ":" + s);
            // …and the source completes later, under "bob"
            provider.state.set("bob");
            source.complete("x");
            assertEquals("alice:x", dependent.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void withContextCaptureUsesTheSameExecutorForDependentStages() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var captured = service.withContextCapture(CompletableFuture.completedFuture("x"));
            boolean virtual = captured.thenApplyAsync(s -> Thread.currentThread().isVirtual())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(virtual, "dependent stages run on this ContextService's ManagedExecutorService");
        }
    }

    @Test
    void getExecutionPropertiesRejectsForeignObjects() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var foreign = new Object();
            assertThrows(IllegalArgumentException.class, () -> service.getExecutionProperties(foreign));
        }
    }

    @Test
    void createContextualProxyDelegatesWithContextAndReportsProperties() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var proxy = service.createContextualProxy(new ContextualProxyTest.GreeterImpl(provider),
                    Map.of("k", "v"), ContextualProxyTest.Greeter.class);
            provider.state.set("bob");
            assertEquals("alice:bob", proxy.greet("bob"));
            assertEquals("bob", provider.state.get());
            assertEquals(Map.of("k", "v"), service.getExecutionProperties(proxy));
        }
    }

    @Test
    void createContextualProxyWithoutPropertiesReadsNull() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var proxy = service.createContextualProxy(new ContextualProxyTest.GreeterImpl(provider),
                    ContextualProxyTest.Greeter.class);
            assertNull(service.getExecutionProperties(proxy));
        }
    }

    @Test
    void createContextualProxyRejectsANullInstance() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var props = Map.<String, String>of();
            var interfaces = new Class<?>[] {ContextualProxyTest.Greeter.class};
            assertThrows(IllegalArgumentException.class,
                    () -> service.createContextualProxy(null, ContextualProxyTest.Greeter.class));
            assertThrows(IllegalArgumentException.class,
                    () -> service.createContextualProxy(null, props, ContextualProxyTest.Greeter.class));
            assertThrows(IllegalArgumentException.class,
                    () -> service.createContextualProxy(null, interfaces));
            assertThrows(IllegalArgumentException.class,
                    () -> service.createContextualProxy(null, props, interfaces));
        }
    }

    @Test
    void contextualProcessorAppliesTheCapturedContextAroundEachCallback() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var seen = new AtomicReference<String>();
            var processor = service.contextualProcessor(new Flow.Processor<String, String>() {
                @Override
                public void subscribe(Flow.Subscriber<? super String> subscriber) {
                    seen.set(provider.state.get());
                }

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    seen.set(provider.state.get());
                }

                @Override
                public void onNext(String item) {
                    seen.set(provider.state.get());
                }

                @Override
                public void onError(Throwable throwable) {
                    seen.set(provider.state.get());
                }

                @Override
                public void onComplete() {
                    seen.set(provider.state.get());
                }
            });
            provider.state.set("bob");
            processor.subscribe(null);
            assertEquals("alice", seen.get());
            processor.onSubscribe(null);
            assertEquals("alice", seen.get());
            processor.onNext("item");
            assertEquals("alice", seen.get());
            processor.onError(new IllegalStateException("expected"));
            assertEquals("alice", seen.get());
            processor.onComplete();
            assertEquals("alice", seen.get());
            assertEquals("bob", provider.state.get(), "the calling thread is left untouched");
        }
    }

    @Test
    void withContextCaptureCopiesTheOutcome() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var stage = new CompletableFuture<String>();
            var copy = service.withContextCapture(stage);
            stage.complete("value");
            assertEquals("value", copy.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void withContextCaptureCopiesTheFailure() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            var stage = new CompletableFuture<String>();
            var copy = service.withContextCapture(stage);
            stage.completeExceptionally(new IllegalStateException("boom"));
            var failure = assertThrows(ExecutionException.class,
                    () -> copy.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(IllegalStateException.class, failure.getCause().getClass());
        }
    }

    @Test
    void withContextCaptureAcceptsACompletionStage() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            CompletionStage<String> stage = CompletableFuture.completedFuture("stage");
            assertEquals("stage", service.withContextCapture(stage).toCompletableFuture()
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void currentContextExecutorRunsAPlainRunnableWithTheCapturedContext() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var snapshot = service.currentContextExecutor();
            provider.state.set("bob");
            var seen = new AtomicReference<String>();
            snapshot.execute(() -> seen.set(provider.state.get()));
            assertEquals("alice", seen.get(), "the snapshot context applies to a plain runnable");
            assertEquals("bob", provider.state.get(), "the calling thread is left untouched");
        }
    }

    @Test
    void createContextualProxyVarargsVariants() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var impl = new ContextualProxyTest.GreeterImpl(provider);
            Object proxy = service.createContextualProxy(impl,
                    new Class<?>[] {ContextualProxyTest.Greeter.class});
            provider.state.set("bob");
            assertEquals("alice:bob", ((ContextualProxyTest.Greeter) proxy).greet("bob"));
            Object withProps = service.createContextualProxy(impl, Map.of("k", "v"),
                    new Class<?>[] {ContextualProxyTest.Greeter.class});
            assertEquals(Map.of("k", "v"), service.getExecutionProperties(withProps));
        }
    }
}
