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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The completable futures of the managed executor of {@link Huygens}: the stages
 * created from them run their actions in the context captured when the future was
 * created, on whatever thread that is.
 */
class ManagedCompletableFutureTest {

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
                } catch (IOException ignored) {
                    // Best-effort cleanup of the temporary directory.
                }
            });
        }
    }

    @BeforeEach
    void saveThreadState() {
        initialTccl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(providerLoader);
        TestThreadContextProvider.EVENTS.clear();
    }

    @AfterEach
    void restoreThreadState() {
        Thread.currentThread().setContextClassLoader(initialTccl);
        TestThreadContextProvider.VALUE.remove();
    }

    private static ManagedExecutorService executor() {
        return Huygens.managedExecutorService("future",
                ExecutorSettings.defaults(), Huygens.contextService(ContextServiceSettings.defaults()));
    }

    private static String currentContextValue() {
        return TestThreadContextProvider.VALUE.get();
    }

    /** Calls the action on a new thread and returns its result; rethrows any failure. */
    private static <T> T callOnWorker(java.util.concurrent.Callable<T> action) throws Exception {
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
        return result.get();
    }

    @Test
    void supplyAsyncStagesSeeTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.supplyAsync(ManagedCompletableFutureTest::currentContextValue);
            assertEquals("submitter", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // The dependent stages see the same captured context.
            assertEquals("submitter", future.thenApply(ignored -> currentContextValue())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("submitter", future.thenApplyAsync(ignored -> currentContextValue())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void thenApplyAsyncWithAnotherExecutorKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.supplyAsync(() -> "start");
            // Even with another executor, the action runs in the captured context.
            assertEquals("submitter", future.thenApplyAsync(ignored -> currentContextValue(), another)
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }

    @Test
    void withContextCaptureKeepsItsOwnClearedSet() throws Exception {
        // A context service that clears the "Test" type.
        ContextService context = Huygens.contextService(
                new ContextServiceSettings(Set.of("Remaining"), Set.of("Test"), Set.of()));
        TestThreadContextProvider.VALUE.set("submitter");
        CompletableFuture<Integer> source = CompletableFuture.completedFuture(1);
        CompletableFuture<Integer> captured = context.withContextCapture(source);
        // The dependent stage sees the cleared "Test" context, not the submitter's value.
        assertNull(captured.thenApply(ignored -> currentContextValue())
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void obtrudeAndCompleteAsyncStayOnTheExecutor() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            // An incomplete future created by the executor.
            CompletableFuture<String> future = executor.newIncompleteFuture();
            // completeAsync schedules the completion on the executor, in the captured context.
            AtomicReference<String> seen = new AtomicReference<>();
            CompletableFuture<String> completed = future.completeAsync(() -> {
                seen.set(currentContextValue());
                return "completed";
            });
            assertEquals("completed", completed.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("submitter", seen.get());
            // obtrudeValue changes the value without going through the executor.
            future.obtrudeValue("obtruded");
            assertEquals("obtruded", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void minimalStageHasNoCompletion() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            CompletionStage<Integer> stage = executor.completedStage(1);
            CompletableFuture<Integer> future = stage.toCompletableFuture();
            assertEquals(1, future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // The future completes independently: a dependent stage can be added.
            assertEquals(2, future.thenApply(x -> x + 1).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void withContextCaptureDependentStageSeesTheCaptureContext() throws Exception {
        ContextService context = Huygens.contextService(ContextServiceSettings.defaults());
        TestThreadContextProvider.VALUE.set("captured");
        CompletableFuture<Integer> source = new CompletableFuture<>();
        CompletableFuture<Integer> captured = context.withContextCapture(source);
        // Complete the source from another thread, with a different context.
        Thread worker = new Thread(() -> {
            TestThreadContextProvider.VALUE.set("other");
            source.complete(1);
        });
        worker.start();
        worker.join();
        // A stage added after completion, from another context, sees the context
        // of the thread that registers the stage, not the withContextCapture call.
        TestThreadContextProvider.VALUE.set("adder");
        assertEquals("adder", captured.thenApply(ignored -> currentContextValue())
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("adder", captured.thenApplyAsync(ignored -> currentContextValue())
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void dependentStageCapturesTheRegisteringThreadContext() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            // The future is created on a thread with value "A".
            CompletableFuture<String> future = callOnWorker(() -> {
                TestThreadContextProvider.VALUE.set("A");
                return executor.newIncompleteFuture();
            });
            // The dependent stage is registered on a thread with value "B".
            CompletableFuture<String> dependent = callOnWorker(() -> {
                TestThreadContextProvider.VALUE.set("B");
                return future.thenApply(ignored -> currentContextValue());
            });
            // The future is completed by a third thread with value "C".
            Thread completer = new Thread(() -> {
                TestThreadContextProvider.VALUE.set("C");
                future.complete("done");
            });
            completer.start();
            completer.join();
            // The action sees "B", the context of the thread that registered the stage.
            assertEquals("B", dependent.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void withContextCaptureFromExecutorUsesTheExecutorForAsync() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            ContextService context = executor.getContextService();
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<Integer> source = new CompletableFuture<>();
            CompletableFuture<Integer> captured = context.withContextCapture(source);
            // Complete the source so the captured future completes.
            source.complete(1);
            // thenApplyAsync without an explicit executor must use the executor,
            // not the common pool. We verify this by checking the thread name.
            AtomicReference<String> threadName = new AtomicReference<>();
            captured.thenApplyAsync(ignored -> {
                threadName.set(Thread.currentThread().getName());
                return currentContextValue();
            }).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(threadName.get().startsWith("future-"),
                    "Expected the executor thread, got: " + threadName.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void minimalCompletionStageKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            CompletionStage<String> minimal = future.minimalCompletionStage();
            CompletableFuture<String> cf = minimal.toCompletableFuture();
            // cf must be a Huygens-aware future: a dependent stage added to it
            // must run in the context captured at registration time, on whatever
            // thread completes the future.
            CompletableFuture<String> dependent = callOnWorker(() -> {
                TestThreadContextProvider.VALUE.set("registrar");
                return cf.thenApply(ignored -> currentContextValue());
            });
            Thread completer = new Thread(() -> {
                TestThreadContextProvider.VALUE.set("completer");
                cf.complete("done");
            });
            completer.start();
            completer.join();
            assertEquals("registrar", dependent.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void thenCombineFamilyKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            CompletableFuture<String> other = CompletableFuture.completedFuture("b");
            CompletableFuture<String> sync = future.thenCombine(other, (t, u) -> currentContextValue());
            CompletableFuture<String> asyncDefault = future.thenCombineAsync(other, (t, u) -> currentContextValue());
            CompletableFuture<String> asyncExplicit = future.thenCombineAsync(other, (t, u) -> currentContextValue(), another);
            // Complete from a thread with no context: the actions must see the captured one.
            Thread completer = new Thread(() -> future.complete("a"));
            completer.start();
            completer.join();
            assertEquals("submitter", sync.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("submitter", asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("submitter", asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }

    @Test
    void thenAcceptBothFamilyKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            CompletableFuture<String> other = CompletableFuture.completedFuture("b");
            AtomicReference<String> seenSync = new AtomicReference<>();
            AtomicReference<String> seenAsyncDefault = new AtomicReference<>();
            AtomicReference<String> seenAsyncExplicit = new AtomicReference<>();
            CompletableFuture<Void> sync = future.thenAcceptBoth(other, (t, u) -> seenSync.set(currentContextValue()));
            CompletableFuture<Void> asyncDefault = future.thenAcceptBothAsync(other, (t, u) -> seenAsyncDefault.set(currentContextValue()));
            CompletableFuture<Void> asyncExplicit = future.thenAcceptBothAsync(other, (t, u) -> seenAsyncExplicit.set(currentContextValue()), another);
            Thread completer = new Thread(() -> future.complete("a"));
            completer.start();
            completer.join();
            sync.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenSync.get());
            asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncDefault.get());
            asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncExplicit.get());
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }

    @Test
    void runAfterBothFamilyKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            CompletableFuture<String> other = CompletableFuture.completedFuture("b");
            AtomicReference<String> seenSync = new AtomicReference<>();
            AtomicReference<String> seenAsyncDefault = new AtomicReference<>();
            AtomicReference<String> seenAsyncExplicit = new AtomicReference<>();
            CompletableFuture<Void> sync = future.runAfterBoth(other, () -> seenSync.set(currentContextValue()));
            CompletableFuture<Void> asyncDefault = future.runAfterBothAsync(other, () -> seenAsyncDefault.set(currentContextValue()));
            CompletableFuture<Void> asyncExplicit = future.runAfterBothAsync(other, () -> seenAsyncExplicit.set(currentContextValue()), another);
            Thread completer = new Thread(() -> future.complete("a"));
            completer.start();
            completer.join();
            sync.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenSync.get());
            asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncDefault.get());
            asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncExplicit.get());
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }

    @Test
    void applyToEitherFamilyKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            CompletableFuture<String> other = new CompletableFuture<>();
            CompletableFuture<String> sync = future.applyToEither(other, t -> currentContextValue());
            CompletableFuture<String> asyncDefault = future.applyToEitherAsync(other, t -> currentContextValue());
            CompletableFuture<String> asyncExplicit = future.applyToEitherAsync(other, t -> currentContextValue(), another);
            Thread completer = new Thread(() -> future.complete("a"));
            completer.start();
            completer.join();
            assertEquals("submitter", sync.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("submitter", asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("submitter", asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }

    @Test
    void acceptEitherFamilyKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            CompletableFuture<String> other = new CompletableFuture<>();
            AtomicReference<String> seenSync = new AtomicReference<>();
            AtomicReference<String> seenAsyncDefault = new AtomicReference<>();
            AtomicReference<String> seenAsyncExplicit = new AtomicReference<>();
            CompletableFuture<Void> sync = future.acceptEither(other, t -> seenSync.set(currentContextValue()));
            CompletableFuture<Void> asyncDefault = future.acceptEitherAsync(other, t -> seenAsyncDefault.set(currentContextValue()));
            CompletableFuture<Void> asyncExplicit = future.acceptEitherAsync(other, t -> seenAsyncExplicit.set(currentContextValue()), another);
            Thread completer = new Thread(() -> future.complete("a"));
            completer.start();
            completer.join();
            sync.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenSync.get());
            asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncDefault.get());
            asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncExplicit.get());
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }

    @Test
    void runAfterEitherFamilyKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            CompletableFuture<String> other = new CompletableFuture<>();
            AtomicReference<String> seenSync = new AtomicReference<>();
            AtomicReference<String> seenAsyncDefault = new AtomicReference<>();
            AtomicReference<String> seenAsyncExplicit = new AtomicReference<>();
            CompletableFuture<Void> sync = future.runAfterEither(other, () -> seenSync.set(currentContextValue()));
            CompletableFuture<Void> asyncDefault = future.runAfterEitherAsync(other, () -> seenAsyncDefault.set(currentContextValue()));
            CompletableFuture<Void> asyncExplicit = future.runAfterEitherAsync(other, () -> seenAsyncExplicit.set(currentContextValue()), another);
            Thread completer = new Thread(() -> future.complete("a"));
            completer.start();
            completer.join();
            sync.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenSync.get());
            asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncDefault.get());
            asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncExplicit.get());
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }

    @Test
    void exceptionallyComposeFamilyKeepsTheContext() throws Exception {
        ManagedExecutorService executor = executor();
        ExecutorService another = Executors.newSingleThreadExecutor();
        try {
            TestThreadContextProvider.VALUE.set("submitter");
            CompletableFuture<String> future = executor.newIncompleteFuture();
            AtomicReference<String> seenSync = new AtomicReference<>();
            AtomicReference<String> seenAsyncDefault = new AtomicReference<>();
            AtomicReference<String> seenAsyncExplicit = new AtomicReference<>();
            CompletableFuture<String> sync = future.exceptionallyCompose(t -> {
                seenSync.set(currentContextValue());
                return CompletableFuture.completedFuture("recovered");
            });
            CompletableFuture<String> asyncDefault = future.exceptionallyComposeAsync(t -> {
                seenAsyncDefault.set(currentContextValue());
                return CompletableFuture.completedFuture("recovered");
            });
            CompletableFuture<String> asyncExplicit = future.exceptionallyComposeAsync(t -> {
                seenAsyncExplicit.set(currentContextValue());
                return CompletableFuture.completedFuture("recovered");
            }, another);
            Thread completer = new Thread(() -> future.completeExceptionally(new IllegalStateException("boom")));
            completer.start();
            completer.join();
            sync.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenSync.get());
            asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncDefault.get());
            asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("submitter", seenAsyncExplicit.get());
        } finally {
            Huygens.shutdown(executor);
            another.shutdownNow();
        }
    }
}
