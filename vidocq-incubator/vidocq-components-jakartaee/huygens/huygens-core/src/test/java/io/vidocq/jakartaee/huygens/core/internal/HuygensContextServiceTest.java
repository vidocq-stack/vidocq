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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import jakarta.enterprise.concurrent.ContextService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The public methods of {@link HuygensContextService} that the other tests do not
 * reach: the executor of the current context, the capture of a completion stage,
 * the contextual proxies of several interfaces, and the signals of a contextual
 * subscriber or processor beyond {@code onNext}.
 */
class HuygensContextServiceTest {

    private static final long TIMEOUT_SECONDS = 10;

    private ContextService context;
    private ClassLoader initialTccl;
    private ClassLoader marker;

    @BeforeEach
    void setUp() {
        context = new HuygensContextService(ContextServiceSettings.defaults());
        initialTccl = Thread.currentThread().getContextClassLoader();
        marker = new ClassLoader() {
        };
    }

    @AfterEach
    void tearDown() {
        Thread.currentThread().setContextClassLoader(initialTccl);
    }

    /** Runs the action while the marker is the context class loader of this thread. */
    private <T> T register(Supplier<T> action) {
        try {
            Thread.currentThread().setContextClassLoader(marker);
            return action.get();
        } finally {
            Thread.currentThread().setContextClassLoader(initialTccl);
        }
    }

    /** Runs the action on a new thread; rethrows any failure of the action. */
    private static void runOnWorker(Runnable action) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        worker.start();
        worker.join();
        Throwable t = failure.get();
        if (t instanceof AssertionError assertionError) {
            throw assertionError;
        }
        if (t instanceof Exception exception) {
            throw exception;
        }
        if (t != null) {
            throw new AssertionError("The worker thread failed", t);
        }
    }

    @Test
    void currentContextExecutorRunsTheCommandWithTheCapturedContext() throws Exception {
        Executor executor = register(() -> context.currentContextExecutor());
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        AtomicReference<ClassLoader> after = new AtomicReference<>();
        ClassLoader other = new ClassLoader() {
        };
        runOnWorker(() -> {
            Thread.currentThread().setContextClassLoader(other);
            executor.execute(() -> seen.set(Thread.currentThread().getContextClassLoader()));
            after.set(Thread.currentThread().getContextClassLoader());
        });
        // The command runs on the calling thread, in the captured context.
        assertSame(marker, seen.get());
        // The context of the calling thread is restored once the command is done.
        assertSame(other, after.get());
    }

    @Test
    void currentContextExecutorRefusesNullAndContextualCommands() {
        Executor executor = context.currentContextExecutor();
        assertThrows(NullPointerException.class, () -> executor.execute(null));
        Runnable contextual = context.contextualRunnable(() -> {
        });
        assertThrows(IllegalArgumentException.class, () -> executor.execute(contextual));
    }

    @Test
    void withContextCaptureOfACompletionStage() throws Exception {
        CompletableFuture<String> source = new CompletableFuture<>();
        CompletionStage<String> captured = register(() -> context.withContextCapture(source));
        // A dependent stage registered in another context sees its own capture,
        // applied when the source completes on another thread.
        CompletionStage<ClassLoader> dependent = register(
                () -> captured.thenApply(t -> Thread.currentThread().getContextClassLoader()));
        runOnWorker(() -> source.complete("value"));
        assertEquals("value", captured.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertSame(marker, dependent.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        CompletableFuture<String> failed = new CompletableFuture<>();
        CompletionStage<String> capturedFailed = register(() -> context.withContextCapture(failed));
        failed.completeExceptionally(new IllegalStateException("boom"));
        CompletableFuture<String> cf = capturedFailed.toCompletableFuture();
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> cf.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
    }

    @Test
    void contextualProxiesOfSeveralInterfaces() throws Exception {
        Greeter greeter = new Greeter();
        Object proxy = register(() -> context.createContextualProxy(greeter, Greeting.class, Farewell.class));
        assertEquals("Hello, World", ((Greeting) proxy).greet("World"));
        assertEquals("Goodbye, World", ((Farewell) proxy).farewell("World"));
        // The method call runs in the context captured when the proxy was created.
        runOnWorker(() -> ((Greeting) proxy).greet("World"));
        assertSame(marker, greeter.seen.get());

        Object withProperties = context.createContextualProxy(greeter, Map.of("vendor_a.key", "value"),
                Greeting.class, Farewell.class);
        assertEquals(Map.of("vendor_a.key", "value"), context.getExecutionProperties(withProperties));
        assertEquals("Hello, World", ((Greeting) withProperties).greet("World"));
    }

    @Test
    void contextualSubscriberAppliesTheContextToEverySignal() throws Exception {
        List<ClassLoader> seen = new ArrayList<>();
        Flow.Subscriber<String> delegate = new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                seen.add(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onNext(String item) {
                seen.add(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onError(Throwable throwable) {
                seen.add(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onComplete() {
                seen.add(Thread.currentThread().getContextClassLoader());
            }
        };
        Flow.Subscriber<String> contextual = register(() -> context.contextualSubscriber(delegate));
        runOnWorker(() -> {
            contextual.onSubscribe(null);
            contextual.onNext("item");
            contextual.onError(new IllegalStateException("boom"));
            contextual.onComplete();
        });
        assertEquals(4, seen.size());
        for (ClassLoader classLoader : seen) {
            assertSame(marker, classLoader);
        }
    }

    @Test
    void contextualProcessorAppliesTheContextToEverySignal() throws Exception {
        List<ClassLoader> seen = new ArrayList<>();
        Flow.Processor<String, String> delegate = new Flow.Processor<>() {
            @Override
            public void subscribe(Flow.Subscriber<? super String> subscriber) {
                seen.add(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                seen.add(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onNext(String item) {
                seen.add(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onError(Throwable throwable) {
                seen.add(Thread.currentThread().getContextClassLoader());
            }

            @Override
            public void onComplete() {
                seen.add(Thread.currentThread().getContextClassLoader());
            }
        };
        Flow.Processor<String, String> contextual = register(() -> context.contextualProcessor(delegate));
        runOnWorker(() -> {
            contextual.subscribe(delegate);
            contextual.onSubscribe(null);
            contextual.onNext("item");
            contextual.onError(new IllegalStateException("boom"));
            contextual.onComplete();
        });
        assertEquals(5, seen.size());
        for (ClassLoader classLoader : seen) {
            assertSame(marker, classLoader);
        }
    }

    interface Greeting {
        String greet(String name);
    }

    interface Farewell {
        String farewell(String name);
    }

    static final class Greeter implements Greeting, Farewell {
        final AtomicReference<ClassLoader> seen = new AtomicReference<>();

        @Override
        public String greet(String name) {
            seen.set(Thread.currentThread().getContextClassLoader());
            return "Hello, " + name;
        }

        @Override
        public String farewell(String name) {
            return "Goodbye, " + name;
        }
    }
}
