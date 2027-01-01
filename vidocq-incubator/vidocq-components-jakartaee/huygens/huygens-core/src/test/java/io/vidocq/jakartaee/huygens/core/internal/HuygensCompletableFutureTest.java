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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import io.vidocq.jakartaee.huygens.core.ExecutorSettings;
import io.vidocq.jakartaee.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every {@link CompletableFuture} method that {@link HuygensCompletableFuture}
 * overrides: the dependent stages run their action in the context captured when
 * the stage is registered, in the plain, asynchronous and asynchronous-with-an-executor
 * forms. The context is observed through the thread context class loader, the only
 * context type the built-in provider carries.
 */
class HuygensCompletableFutureTest {

    private static final long TIMEOUT_SECONDS = 10;

    private HuygensContextService context;
    private ExecutorService async;
    private ClassLoader initialTccl;
    private ClassLoader marker;

    @BeforeEach
    void setUp() {
        context = new HuygensContextService(ContextServiceSettings.defaults());
        async = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "huygens-completable-future-test");
            thread.setDaemon(true);
            return thread;
        });
        initialTccl = Thread.currentThread().getContextClassLoader();
        marker = new ClassLoader() {
        };
    }

    @AfterEach
    void tearDown() {
        Thread.currentThread().setContextClassLoader(initialTccl);
        async.shutdownNow();
    }

    /** A future with no default executor, backed by the context service. */
    private HuygensCompletableFuture<String> future() {
        return new HuygensCompletableFuture<>(null, context);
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

    /** The context an action must see: the marker of the registering thread. */
    private void assertContext() {
        assertSame(marker, Thread.currentThread().getContextClassLoader());
    }

    @Test
    void thenApplyFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<Integer> plain = register(() -> future.thenApply(t -> {
            assertContext();
            return t.length();
        }));
        CompletableFuture<Integer> asyncDefault = register(() -> future.thenApplyAsync(t -> {
            assertContext();
            return t.length();
        }));
        CompletableFuture<Integer> asyncExplicit = register(() -> future.thenApplyAsync(t -> {
            assertContext();
            return t.length();
        }, async));
        future.complete("hello");
        assertEquals(5, plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void thenAcceptFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        AtomicReference<String> seenPlain = new AtomicReference<>();
        AtomicReference<String> seenAsync = new AtomicReference<>();
        AtomicReference<String> seenExplicit = new AtomicReference<>();
        CompletableFuture<Void> plain = register(() -> future.thenAccept(t -> {
            assertContext();
            seenPlain.set(t);
        }));
        CompletableFuture<Void> asyncDefault = register(() -> future.thenAcceptAsync(t -> {
            assertContext();
            seenAsync.set(t);
        }));
        CompletableFuture<Void> asyncExplicit = register(() -> future.thenAcceptAsync(t -> {
            assertContext();
            seenExplicit.set(t);
        }, async));
        future.complete("hello");
        plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("hello", seenPlain.get());
        assertEquals("hello", seenAsync.get());
        assertEquals("hello", seenExplicit.get());
    }

    @Test
    void thenRunFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        AtomicBoolean ranPlain = new AtomicBoolean();
        AtomicBoolean ranAsync = new AtomicBoolean();
        AtomicBoolean ranExplicit = new AtomicBoolean();
        CompletableFuture<Void> plain = register(() -> future.thenRun(() -> {
            assertContext();
            ranPlain.set(true);
        }));
        CompletableFuture<Void> asyncDefault = register(() -> future.thenRunAsync(() -> {
            assertContext();
            ranAsync.set(true);
        }));
        CompletableFuture<Void> asyncExplicit = register(() -> future.thenRunAsync(() -> {
            assertContext();
            ranExplicit.set(true);
        }, async));
        future.complete("hello");
        plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(ranPlain.get());
        assertTrue(ranAsync.get());
        assertTrue(ranExplicit.get());
    }

    @Test
    void thenComposeFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<Integer> plain = register(() -> future.thenCompose(t -> {
            assertContext();
            return CompletableFuture.completedFuture(t.length());
        }));
        CompletableFuture<Integer> asyncDefault = register(() -> future.thenComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture(t.length());
        }));
        CompletableFuture<Integer> asyncExplicit = register(() -> future.thenComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture(t.length());
        }, async));
        future.complete("hello");
        assertEquals(5, plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void handleFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> plain = register(() -> future.handle((t, e) -> {
            assertContext();
            return e == null ? "no-error" : "error:" + e.getClass().getSimpleName();
        }));
        CompletableFuture<String> asyncDefault = register(() -> future.handleAsync((t, e) -> {
            assertContext();
            return e == null ? "no-error" : "error:" + e.getClass().getSimpleName();
        }));
        CompletableFuture<String> asyncExplicit = register(() -> future.handleAsync((t, e) -> {
            assertContext();
            return e == null ? "no-error" : "error:" + e.getClass().getSimpleName();
        }, async));
        future.completeExceptionally(new IllegalStateException("boom"));
        assertEquals("error:IllegalStateException", plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("error:IllegalStateException", asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("error:IllegalStateException", asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void whenCompleteFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        AtomicReference<String> seenPlain = new AtomicReference<>();
        AtomicReference<String> seenAsync = new AtomicReference<>();
        AtomicReference<String> seenExplicit = new AtomicReference<>();
        CompletableFuture<String> plain = register(() -> future.whenComplete((t, e) -> {
            assertContext();
            seenPlain.set(e == null ? t : e.getClass().getSimpleName());
        }));
        CompletableFuture<String> asyncDefault = register(() -> future.whenCompleteAsync((t, e) -> {
            assertContext();
            seenAsync.set(e == null ? t : e.getClass().getSimpleName());
        }));
        CompletableFuture<String> asyncExplicit = register(() -> future.whenCompleteAsync((t, e) -> {
            assertContext();
            seenExplicit.set(e == null ? t : e.getClass().getSimpleName());
        }, async));
        future.complete("hello");
        // whenComplete passes the outcome through: the stages complete with the value.
        assertEquals("hello", plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello", asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello", asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello", seenPlain.get());
        assertEquals("hello", seenAsync.get());
        assertEquals("hello", seenExplicit.get());
    }

    @Test
    void exceptionallyFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> plain = register(() -> future.exceptionally(t -> {
            assertContext();
            return "recovered";
        }));
        CompletableFuture<String> asyncDefault = register(() -> future.exceptionallyAsync(t -> {
            assertContext();
            return "recovered";
        }));
        CompletableFuture<String> asyncExplicit = register(() -> future.exceptionallyAsync(t -> {
            assertContext();
            return "recovered";
        }, async));
        future.completeExceptionally(new IllegalStateException("boom"));
        assertEquals("recovered", plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void exceptionallyComposeFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> plain = register(() -> future.exceptionallyCompose(t -> {
            assertContext();
            return CompletableFuture.completedFuture("recovered");
        }));
        CompletableFuture<String> asyncDefault = register(() -> future.exceptionallyComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture("recovered");
        }));
        CompletableFuture<String> asyncExplicit = register(() -> future.exceptionallyComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture("recovered");
        }, async));
        future.completeExceptionally(new IllegalStateException("boom"));
        assertEquals("recovered", plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void thenCombineFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> other = CompletableFuture.completedFuture("!");
        CompletableFuture<String> plain = register(() -> future.thenCombine(other, (t, u) -> {
            assertContext();
            return t + u;
        }));
        CompletableFuture<String> asyncDefault = register(() -> future.thenCombineAsync(other, (t, u) -> {
            assertContext();
            return t + u;
        }));
        CompletableFuture<String> asyncExplicit = register(() -> future.thenCombineAsync(other, (t, u) -> {
            assertContext();
            return t + u;
        }, async));
        future.complete("hello");
        assertEquals("hello!", plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello!", asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello!", asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void thenAcceptBothFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> other = CompletableFuture.completedFuture("!");
        AtomicReference<String> seenPlain = new AtomicReference<>();
        AtomicReference<String> seenAsync = new AtomicReference<>();
        AtomicReference<String> seenExplicit = new AtomicReference<>();
        CompletableFuture<Void> plain = register(() -> future.thenAcceptBoth(other, (t, u) -> {
            assertContext();
            seenPlain.set(t + u);
        }));
        CompletableFuture<Void> asyncDefault = register(() -> future.thenAcceptBothAsync(other, (t, u) -> {
            assertContext();
            seenAsync.set(t + u);
        }));
        CompletableFuture<Void> asyncExplicit = register(() -> future.thenAcceptBothAsync(other, (t, u) -> {
            assertContext();
            seenExplicit.set(t + u);
        }, async));
        future.complete("hello");
        plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("hello!", seenPlain.get());
        assertEquals("hello!", seenAsync.get());
        assertEquals("hello!", seenExplicit.get());
    }

    @Test
    void runAfterBothFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> other = CompletableFuture.completedFuture("!");
        AtomicBoolean ranPlain = new AtomicBoolean();
        AtomicBoolean ranAsync = new AtomicBoolean();
        AtomicBoolean ranExplicit = new AtomicBoolean();
        CompletableFuture<Void> plain = register(() -> future.runAfterBoth(other, () -> {
            assertContext();
            ranPlain.set(true);
        }));
        CompletableFuture<Void> asyncDefault = register(() -> future.runAfterBothAsync(other, () -> {
            assertContext();
            ranAsync.set(true);
        }));
        CompletableFuture<Void> asyncExplicit = register(() -> future.runAfterBothAsync(other, () -> {
            assertContext();
            ranExplicit.set(true);
        }, async));
        future.complete("hello");
        plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(ranPlain.get());
        assertTrue(ranAsync.get());
        assertTrue(ranExplicit.get());
    }

    @Test
    void applyToEitherFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> other = new CompletableFuture<>();
        CompletableFuture<Integer> plain = register(() -> future.applyToEither(other, t -> {
            assertContext();
            return t.length();
        }));
        CompletableFuture<Integer> asyncDefault = register(() -> future.applyToEitherAsync(other, t -> {
            assertContext();
            return t.length();
        }));
        CompletableFuture<Integer> asyncExplicit = register(() -> future.applyToEitherAsync(other, t -> {
            assertContext();
            return t.length();
        }, async));
        future.complete("hello");
        assertEquals(5, plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void acceptEitherFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> other = new CompletableFuture<>();
        AtomicReference<String> seenPlain = new AtomicReference<>();
        AtomicReference<String> seenAsync = new AtomicReference<>();
        AtomicReference<String> seenExplicit = new AtomicReference<>();
        CompletableFuture<Void> plain = register(() -> future.acceptEither(other, t -> {
            assertContext();
            seenPlain.set(t);
        }));
        CompletableFuture<Void> asyncDefault = register(() -> future.acceptEitherAsync(other, t -> {
            assertContext();
            seenAsync.set(t);
        }));
        CompletableFuture<Void> asyncExplicit = register(() -> future.acceptEitherAsync(other, t -> {
            assertContext();
            seenExplicit.set(t);
        }, async));
        future.complete("hello");
        plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("hello", seenPlain.get());
        assertEquals("hello", seenAsync.get());
        assertEquals("hello", seenExplicit.get());
    }

    @Test
    void runAfterEitherFamilyRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> other = new CompletableFuture<>();
        AtomicBoolean ranPlain = new AtomicBoolean();
        AtomicBoolean ranAsync = new AtomicBoolean();
        AtomicBoolean ranExplicit = new AtomicBoolean();
        CompletableFuture<Void> plain = register(() -> future.runAfterEither(other, () -> {
            assertContext();
            ranPlain.set(true);
        }));
        CompletableFuture<Void> asyncDefault = register(() -> future.runAfterEitherAsync(other, () -> {
            assertContext();
            ranAsync.set(true);
        }));
        CompletableFuture<Void> asyncExplicit = register(() -> future.runAfterEitherAsync(other, () -> {
            assertContext();
            ranExplicit.set(true);
        }, async));
        future.complete("hello");
        plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncDefault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        asyncExplicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(ranPlain.get());
        assertTrue(ranAsync.get());
        assertTrue(ranExplicit.get());
    }

    @Test
    void completeAsyncRunsInTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = future();
        CompletableFuture<String> plain = register(() -> future.completeAsync(() -> {
            assertContext();
            return "completed";
        }));
        CompletableFuture<String> explicit = register(() -> future.completeAsync(() -> {
            assertContext();
            return "completed";
        }, async));
        assertEquals("completed", plain.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("completed", explicit.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void joinAndGetGiveBackThePermitWhileWaiting() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("waiting", ExecutorSettings.defaults(), null);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CompletableFuture<String> joined = executor.newIncompleteFuture();
            CompletableFuture<String> got = executor.newIncompleteFuture();
            // The completer completes only after a short wait, so the futures are not
            // done when join() and get() are called: they wait without the permit.
            Thread completer = new Thread(() -> {
                try {
                    release.await(100, TimeUnit.MILLISECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                joined.complete("done");
                got.complete("done");
            });
            completer.start();
            assertEquals("done", joined.join());
            assertEquals("done", got.get());
            completer.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            // The futures are done: the waits return at once.
            assertEquals("done", joined.get(1, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }

    @Test
    void timedGetOfAnIncompleteFutureTimesOut() {
        ManagedExecutorService executor = Huygens.managedExecutorService("timed", ExecutorSettings.defaults(), null);
        try {
            CompletableFuture<String> future = executor.newIncompleteFuture();
            assertThrows(TimeoutException.class, () -> future.get(50, TimeUnit.MILLISECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
        // Without a Huygens executor the wait goes straight to the JDK implementation.
        HuygensCompletableFuture<String> plain = new HuygensCompletableFuture<>(null, null);
        assertThrows(TimeoutException.class, () -> plain.get(50, TimeUnit.MILLISECONDS));
    }

    @Test
    void orTimeoutAndCompleteOnTimeout() throws Exception {
        HuygensCompletableFuture<String> timedOut = future();
        assertSame(timedOut, timedOut.orTimeout(50, TimeUnit.MILLISECONDS));
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> timedOut.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, failure.getCause());

        HuygensCompletableFuture<String> defaulted = future();
        assertSame(defaulted, defaulted.completeOnTimeout("default", 50, TimeUnit.MILLISECONDS));
        assertEquals("default", defaulted.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void copyAndToCompletableFuture() {
        HuygensCompletableFuture<String> future = future();
        future.complete("value");
        assertSame(future, future.toCompletableFuture());
        CompletableFuture<String> copy = future.copy();
        assertNotSame(future, copy);
        assertInstanceOf(HuygensCompletableFuture.class, copy);
        assertEquals("value", copy.join());
        // The copy is independent of the original.
        future.obtrudeValue("changed");
        assertEquals("value", copy.join());
    }

    @Test
    void withoutAContextServiceTheActionsRunPlain() throws Exception {
        HuygensCompletableFuture<String> future = new HuygensCompletableFuture<>(null, null);
        future.complete("ab");
        // One call per context wrapper: the capture is null, the action runs as is.
        assertEquals(2, future.thenApply(String::length).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        AtomicReference<String> seen = new AtomicReference<>();
        future.thenAccept(seen::set).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("ab", seen.get());
        AtomicBoolean ran = new AtomicBoolean();
        future.thenRun(() -> ran.set(true)).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(ran.get());
        assertEquals(2, future.thenCompose(t -> CompletableFuture.completedFuture(t.length()))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("ab", future.handle((t, e) -> t).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        AtomicReference<String> whenSeen = new AtomicReference<>();
        future.whenComplete((t, e) -> whenSeen.set(t)).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("ab", whenSeen.get());
        assertEquals("ab!", future.thenCombine(CompletableFuture.completedFuture("!"), (t, u) -> t + u)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        AtomicReference<String> bothSeen = new AtomicReference<>();
        future.thenAcceptBoth(CompletableFuture.completedFuture("!"), (t, u) -> bothSeen.set(t + u))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("ab!", bothSeen.get());
        AtomicBoolean bothRan = new AtomicBoolean();
        future.runAfterBoth(CompletableFuture.completedFuture("!"), () -> bothRan.set(true))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(bothRan.get());
        assertEquals("ab", future.applyToEither(new CompletableFuture<>(), t -> t)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        AtomicReference<String> eitherSeen = new AtomicReference<>();
        future.acceptEither(new CompletableFuture<>(), eitherSeen::set).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("ab", eitherSeen.get());
        AtomicBoolean eitherRan = new AtomicBoolean();
        future.runAfterEither(new CompletableFuture<>(), () -> eitherRan.set(true))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(eitherRan.get());
        // The asynchronous forms without an executor use the JDK default: the executor is null.
        assertEquals(2, future.thenApplyAsync(String::length).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(2, future.thenComposeAsync(t -> CompletableFuture.completedFuture(t.length()))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        // The exceptional methods have their own null-capture branch.
        HuygensCompletableFuture<String> failed = new HuygensCompletableFuture<>(null, null);
        failed.completeExceptionally(new IllegalStateException("boom"));
        assertEquals("recovered", failed.exceptionally(t -> "recovered").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", failed.exceptionallyAsync(t -> "recovered").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", failed.exceptionallyAsync(t -> "recovered", async).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", failed.exceptionallyCompose(t -> CompletableFuture.completedFuture("recovered"))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", failed.exceptionallyComposeAsync(t -> CompletableFuture.completedFuture("recovered"))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", failed.exceptionallyComposeAsync(t -> CompletableFuture.completedFuture("recovered"), async)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        // completeAsync with a null capture, with and without an executor.
        HuygensCompletableFuture<String> pending = new HuygensCompletableFuture<>(null, null);
        assertEquals("completed", pending.completeAsync(() -> "completed").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        HuygensCompletableFuture<String> pendingExplicit = new HuygensCompletableFuture<>(null, null);
        assertEquals("completed", pendingExplicit.completeAsync(() -> "completed", async)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }
}
