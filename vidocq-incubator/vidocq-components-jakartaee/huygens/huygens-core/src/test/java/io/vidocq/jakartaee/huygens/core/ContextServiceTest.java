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
package io.vidocq.jakartaee.huygens.core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The context service of {@link Huygens}: the thread context of the calling
 * thread is captured when a contextual object is created, and applied when the
 * object runs, on whatever thread that is, per the {@link ContextServiceSettings}.
 * The tests use the "Test" context type of {@link TestThreadContextProvider} and
 * the built-in "Application" type (the thread context class loader).
 */
class ContextServiceTest {

    private static final long TIMEOUT_SECONDS = 10;

    private static Path providerDir;
    private static URLClassLoader providerLoader;

    private ClassLoader initialTccl;

    @BeforeAll
    static void installTestProvider() throws Exception {
        providerDir = Files.createTempDirectory("huygens-test-provider");
        TestProviderFixtures.writeProvider(providerDir);
        providerLoader = TestProviderFixtures.providerLoader(providerDir);
    }

    @AfterAll
    static void removeTestProvider() throws Exception {
        providerLoader.close();
        try (var paths = Files.walk(providerDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException _) {
                    // Best-effort cleanup of the temporary directory.
                }
            });
        }
    }

    @BeforeEach
    void saveThreadState() {
        initialTccl = Thread.currentThread().getContextClassLoader();
        // The context service loads its providers with the ServiceLoader, which
        // uses the thread context class loader: the emitted test provider is
        // discovered through the loader of its own directory.
        Thread.currentThread().setContextClassLoader(providerLoader);
        TestThreadContextProvider.EVENTS.clear();
    }

    @AfterEach
    void restoreThreadState() {
        Thread.currentThread().setContextClassLoader(initialTccl);
        TestThreadContextProvider.VALUE.remove();
    }

    private static ContextService contextService() {
        return Huygens.contextService(ContextServiceSettings.defaults());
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
        rethrow(failure.get());
    }

    /** Calls the action on a new thread and returns its result; rethrows any failure. */
    private static <T> T callOnWorker(Callable<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                result.set(action.call());
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        worker.start();
        worker.join();
        rethrow(failure.get());
        return result.get();
    }

    private static void rethrow(Throwable t) throws Exception {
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
    void contextualRunnableSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter");
        Runnable contextual = context.contextualRunnable(() -> seen.set(TestThreadContextProvider.VALUE.get()));
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        runOnWorker(contextual::run);
        assertEquals("submitter", seen.get());
        assertEquals("changed-after-capture", TestThreadContextProvider.VALUE.get());
    }

    @Test
    void clearedTypeIsCleared() throws Exception {
        ContextService context = Huygens.contextService(
                new ContextServiceSettings(Set.of("Remaining"), Set.of("Test"), Set.of()));
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter-value");
        Runnable contextual = context.contextualRunnable(() -> seen.set(TestThreadContextProvider.VALUE.get()));
        runOnWorker(() -> {
            TestThreadContextProvider.VALUE.set("worker-value");
            contextual.run();
            assertEquals("worker-value", TestThreadContextProvider.VALUE.get());
        });
        assertNull(seen.get());
    }

    @Test
    void unchangedTypeIsLeftAlone() throws Exception {
        ContextService context = Huygens.contextService(
                new ContextServiceSettings(Set.of("Remaining"), Set.of("Transaction"), Set.of("Test")));
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter-value");
        Runnable contextual = context.contextualRunnable(() -> seen.set(TestThreadContextProvider.VALUE.get()));
        runOnWorker(() -> {
            TestThreadContextProvider.VALUE.set("worker-value");
            contextual.run();
            assertEquals("worker-value", TestThreadContextProvider.VALUE.get());
        });
        assertEquals("worker-value", seen.get());
    }

    @Test
    void unnamedTypeIsClearedWhenRemainingIsInNoList() throws Exception {
        // "Test" is named nowhere and "Remaining" is in no list: it is implicitly
        // cleared, so the executing thread's value must not leak.
        ContextService context = Huygens.contextService(
                new ContextServiceSettings(Set.of(), Set.of(), Set.of()));
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter-value");
        Runnable contextual = context.contextualRunnable(() -> seen.set(TestThreadContextProvider.VALUE.get()));
        runOnWorker(() -> {
            TestThreadContextProvider.VALUE.set("worker-value");
            contextual.run();
        });
        assertNull(seen.get());
    }

    @Test
    void remainingInClearedClearsUnnamedTypes() throws Exception {
        // "Test" is named nowhere and "Remaining" is in cleared: every unnamed
        // type is cleared, so the executing thread's value must not leak.
        ContextService context = Huygens.contextService(
                new ContextServiceSettings(Set.of(), Set.of("Remaining"), Set.of()));
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter-value");
        Runnable contextual = context.contextualRunnable(() -> seen.set(TestThreadContextProvider.VALUE.get()));
        runOnWorker(() -> {
            TestThreadContextProvider.VALUE.set("worker-value");
            contextual.run();
        });
        assertNull(seen.get());
    }

    @Test
    void remainingInUnchangedLeavesUnnamedTypesAlone() throws Exception {
        // "Test" is named nowhere and "Remaining" is in unchanged: the executing
        // thread's value is left alone.
        ContextService context = Huygens.contextService(
                new ContextServiceSettings(Set.of(), Set.of(), Set.of("Remaining")));
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter-value");
        Runnable contextual = context.contextualRunnable(() -> seen.set(TestThreadContextProvider.VALUE.get()));
        runOnWorker(() -> {
            TestThreadContextProvider.VALUE.set("worker-value");
            contextual.run();
        });
        assertEquals("worker-value", seen.get());
    }

    @Test
    void submitCompletesExceptionallyWhenBeginThrows() {
        ContextService context = contextService();
        ManagedExecutorService executor = Huygens.managedExecutorService("fail-begin", ExecutorSettings.defaults(), context);
        try {
            // The snapshot captured with the value "fail" refuses to begin.
            TestThreadContextProvider.VALUE.set("fail");
            Future<String> future = executor.submit(() -> "should-not-run");
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void supplyAsyncCompletesExceptionallyWhenBeginThrows() {
        ContextService context = contextService();
        ManagedExecutorService executor = Huygens.managedExecutorService("fail-begin-async", ExecutorSettings.defaults(), context);
        try {
            TestThreadContextProvider.VALUE.set("fail");
            CompletableFuture<String> future = executor.supplyAsync(() -> "should-not-run");
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void getExecutionPropertiesReturnsNullWhenNoPropertiesGiven() {
        ContextService context = contextService();
        Runnable instance = () -> {
        };
        Object proxy = context.createContextualProxy(instance, Runnable.class);
        assertNull(context.getExecutionProperties(proxy));
    }

    @Test
    void getExecutionPropertiesReturnsGivenProperties() {
        ContextService context = contextService();
        Runnable instance = () -> {
        };
        Map<String, String> properties = Map.of("vendor_a.key", "value");
        Object proxy = context.createContextualProxy(instance, properties, Runnable.class);
        assertEquals(properties, context.getExecutionProperties(proxy));
    }

    @Test
    void getExecutionPropertiesReturnsEmptyMapWhenEmptyPropertiesGiven() {
        ContextService context = contextService();
        Runnable instance = () -> {
        };
        Object proxy = context.createContextualProxy(instance, Map.of(), Runnable.class);
        assertEquals(Map.of(), context.getExecutionProperties(proxy));
    }

    @Test
    void restoresInReverseOrderAfterAThrow() {
        ContextService context = contextService();
        TestThreadContextProvider.VALUE.set("v1");
        Runnable inner = context.contextualRunnable(() -> {
            throw new IllegalStateException("boom");
        });
        TestThreadContextProvider.VALUE.set("v2");
        AtomicBoolean caught = new AtomicBoolean();
        Runnable outer = context.contextualRunnable(() -> {
            try {
                inner.run();
            } catch (IllegalStateException _) {
                caught.set(true);
            }
        });
        TestThreadContextProvider.VALUE.set("v3");
        outer.run();
        assertTrue(caught.get());
        assertEquals("v3", TestThreadContextProvider.VALUE.get());
        assertEquals(TestThreadContextProvider.EVENTS, List.of("begin:v2", "begin:v1", "end:v1", "end:v2"));
    }

    @Test
    void aBeginThatThrowsEndsTheBegunOnes() throws Exception {
        ContextService context = contextService();
        ClassLoader captured = new ClassLoader() {
        };
        Thread.currentThread().setContextClassLoader(captured);
        // This snapshot is captured with the value "fail": its begin() throws.
        TestThreadContextProvider.VALUE.set("fail");
        AtomicBoolean ran = new AtomicBoolean();
        Runnable contextual = context.contextualRunnable(() -> ran.set(true));

        ClassLoader marker = new ClassLoader() {
        };
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicReference<ClassLoader> tcclAfter = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            Thread.currentThread().setContextClassLoader(marker);
            try {
                contextual.run();
            } catch (Throwable t) {
                thrown.set(t);
            }
            tcclAfter.set(Thread.currentThread().getContextClassLoader());
        });
        worker.start();
        worker.join();
        assertInstanceOf(IllegalStateException.class, thrown.get());
        assertFalse(ran.get());
        // The "Application" context begun before the failing one was ended: the
        // class loader of the worker thread is back to what it was.
        assertSame(marker, tcclAfter.get());
    }

    @Test
    void alreadyContextualInputIsRefused() {
        ContextService context = contextService();
        Runnable contextual = context.contextualRunnable(() -> {
        });
        assertThrows(IllegalArgumentException.class, () -> context.contextualRunnable(contextual));
        Supplier<String> supplier = context.contextualSupplier(() -> "x");
        assertThrows(IllegalArgumentException.class, () -> context.contextualSupplier(supplier));
    }

    @Test
    void submittedTaskSeesTheSubmittersContext() throws Exception {
        ContextService context = contextService();
        ManagedExecutorService executor = Huygens.managedExecutorService("context", ExecutorSettings.defaults(), context);
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            Callable<String> task = TestThreadContextProvider.VALUE::get;
            Future<String> future = executor.submit(task);
            assertEquals("submitter", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void applicationContextCarriesTheClassLoader() throws Exception {
        ContextService context = contextService();
        ClassLoader captured = new ClassLoader() {
        };
        Thread.currentThread().setContextClassLoader(captured);
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        Runnable contextual = context.contextualRunnable(() -> seen.set(Thread.currentThread().getContextClassLoader()));

        ClassLoader workerTccl = new ClassLoader() {
        };
        AtomicReference<ClassLoader> after = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            Thread.currentThread().setContextClassLoader(workerTccl);
            contextual.run();
            after.set(Thread.currentThread().getContextClassLoader());
        });
        worker.start();
        worker.join();
        assertSame(captured, seen.get());
        assertSame(workerTccl, after.get());
    }

    @Test
    void clearedApplicationContextUsesTheSystemClassLoader() throws Exception {
        ContextService context = Huygens.contextService(
                new ContextServiceSettings(Set.of("Remaining"), Set.of("Transaction", "Application"), Set.of()));
        ClassLoader captured = new ClassLoader() {
        };
        Thread.currentThread().setContextClassLoader(captured);
        AtomicReference<ClassLoader> seen = new AtomicReference<>();
        Runnable contextual = context.contextualRunnable(() -> seen.set(Thread.currentThread().getContextClassLoader()));

        ClassLoader workerTccl = new ClassLoader() {
        };
        AtomicReference<ClassLoader> after = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            Thread.currentThread().setContextClassLoader(workerTccl);
            contextual.run();
            after.set(Thread.currentThread().getContextClassLoader());
        });
        worker.start();
        worker.join();
        assertSame(ClassLoader.getSystemClassLoader(), seen.get());
        assertSame(workerTccl, after.get());
    }

    @Test
    void unknownContextTypeListedFails() {
        ContextServiceSettings unknownPropagated = new ContextServiceSettings(
                Set.of("Remaining", "NoSuchContextType"), Set.of(), Set.of());
        ContextServiceSettings unknownCleared = new ContextServiceSettings(
                Set.of(), Set.of("NoSuchContextType"), Set.of());
        ContextServiceSettings unknownUnchanged = new ContextServiceSettings(
                Set.of(), Set.of(), Set.of("NoSuchContextType"));
        assertThrows(IllegalStateException.class, () -> Huygens.contextService(unknownPropagated));
        assertThrows(IllegalStateException.class, () -> Huygens.contextService(unknownCleared));
        assertThrows(IllegalStateException.class, () -> Huygens.contextService(unknownUnchanged));
        // "Transaction" and "Remaining" are built-in identifiers, "Application"
        // has its built-in provider: none of them requires a provider service.
        assertDoesNotThrow(() -> Huygens.contextService(
                new ContextServiceSettings(Set.of(), Set.of("Transaction"), Set.of())));
        assertDoesNotThrow(() -> Huygens.contextService(
                new ContextServiceSettings(Set.of("Application", "Remaining"), Set.of(), Set.of())));
    }

    @Test
    void contextualCallableSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        TestThreadContextProvider.VALUE.set("submitter");
        Callable<String> contextual = context.contextualCallable(TestThreadContextProvider.VALUE::get);
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        assertEquals("submitter", callOnWorker(contextual::call));
    }

    @Test
    void contextualSupplierSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        TestThreadContextProvider.VALUE.set("submitter");
        Supplier<String> contextual = context.contextualSupplier(TestThreadContextProvider.VALUE::get);
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        assertEquals("submitter", callOnWorker(contextual::get));
    }

    @Test
    void contextualFunctionSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        TestThreadContextProvider.VALUE.set("submitter");
        Function<String, String> contextual = context.contextualFunction(ignored -> TestThreadContextProvider.VALUE.get());
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        assertEquals("submitter", callOnWorker(() -> contextual.apply("ignored")));
    }

    @Test
    void contextualBiFunctionSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        TestThreadContextProvider.VALUE.set("submitter");
        BiFunction<String, String, String> contextual = context.contextualFunction((a, b) -> TestThreadContextProvider.VALUE.get());
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        assertEquals("submitter", callOnWorker(() -> contextual.apply("a", "b")));
    }

    @Test
    void contextualConsumerSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter");
        Consumer<String> contextual = context.contextualConsumer(ignored -> seen.set(TestThreadContextProvider.VALUE.get()));
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        runOnWorker(() -> contextual.accept("ignored"));
        assertEquals("submitter", seen.get());
    }

    @Test
    void contextualBiConsumerSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        AtomicReference<String> seen = new AtomicReference<>();
        TestThreadContextProvider.VALUE.set("submitter");
        BiConsumer<String, String> contextual = context.contextualConsumer((a, b) -> seen.set(TestThreadContextProvider.VALUE.get()));
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        runOnWorker(() -> contextual.accept("a", "b"));
        assertEquals("submitter", seen.get());
    }

    @Test
    void contextualSubscriberSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        AtomicReference<String> seen = new AtomicReference<>();
        Flow.Subscriber<String> delegate = new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                // No subscription is signalled in this test.
            }

            @Override
            public void onNext(String item) {
                seen.set(TestThreadContextProvider.VALUE.get());
            }

            @Override
            public void onError(Throwable throwable) {
                // No error is signalled in this test.
            }

            @Override
            public void onComplete() {
                // No completion is signalled in this test.
            }
        };
        TestThreadContextProvider.VALUE.set("submitter");
        Flow.Subscriber<String> contextual = context.contextualSubscriber(delegate);
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        runOnWorker(() -> contextual.onNext("item"));
        assertEquals("submitter", seen.get());
    }

    @Test
    void contextualProcessorSeesTheCapturedValue() throws Exception {
        ContextService context = contextService();
        AtomicReference<String> seen = new AtomicReference<>();
        Flow.Processor<String, String> delegate = new Flow.Processor<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                // No subscription is signalled in this test.
            }

            @Override
            public void onNext(String item) {
                seen.set(TestThreadContextProvider.VALUE.get());
            }

            @Override
            public void onError(Throwable throwable) {
                // No error is signalled in this test.
            }

            @Override
            public void onComplete() {
                // No completion is signalled in this test.
            }

            @Override
            public void subscribe(Flow.Subscriber<? super String> subscriber) {
                // No subscriber is attached in this test.
            }
        };
        TestThreadContextProvider.VALUE.set("submitter");
        Flow.Processor<String, String> contextual = context.contextualProcessor(delegate);
        TestThreadContextProvider.VALUE.set("changed-after-capture");
        runOnWorker(() -> contextual.onNext("item"));
        assertEquals("submitter", seen.get());
    }
}
