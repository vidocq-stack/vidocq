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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import io.vidocq.jakartaee.huygens.core.ExecutorSettings;
import io.vidocq.jakartaee.huygens.core.Huygens;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The minimal completion stage of {@link HuygensCompletableFuture}: every dependent
 * stage method delegates to the wrapped future, so the context capture of the
 * registering thread applies, and {@code toCompletableFuture()} returns a new
 * incomplete {@link HuygensCompletableFuture}. The stage offers no completion:
 * it is not a {@link CompletableFuture}, so neither {@code complete} nor
 * {@code join} is available on it.
 */
class HuygensMinimalStageTest {

    private static final long TIMEOUT_SECONDS = 10;

    private HuygensContextService context;
    private ExecutorService async;
    private ClassLoader initialTccl;
    private ClassLoader marker;

    @BeforeEach
    void setUp() {
        context = new HuygensContextService(ContextServiceSettings.defaults());
        async = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "huygens-minimal-stage-test");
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
    void theMinimalStageOffersNoCompletion() {
        HuygensCompletableFuture<String> future = new HuygensCompletableFuture<>(null, context);
        CompletionStage<String> minimal = future.minimalCompletionStage();
        // complete and join are not offered: the stage is not a CompletableFuture.
        assertFalse(minimal instanceof CompletableFuture);
        CompletableFuture<String> cf = minimal.toCompletableFuture();
        assertNotSame(future, cf);
        assertFalse(cf.isDone());
        assertInstanceOf(HuygensCompletableFuture.class, cf);
    }

    @Test
    void minimalStagesOfCompletedAndFailedStages() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("minimal",
                ExecutorSettings.defaults(), context);
        try {
            CompletionStage<String> completed = register(
                    () -> executor.completedStage("value").toCompletableFuture().minimalCompletionStage());
            CompletionStage<String> applied = register(() -> completed.thenApply(t -> {
                assertContext();
                return t;
            }));
            assertEquals("value", applied.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

            CompletionStage<String> failed = register(
                    () -> executor.<String>failedStage(new IllegalStateException("boom")).toCompletableFuture()
                            .minimalCompletionStage());
            CompletionStage<String> recovered = register(() -> failed.exceptionally(t -> {
                assertContext();
                return "recovered";
            }));
            assertEquals("recovered", recovered.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void applyAndAcceptMethodsDelegateWithTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = new HuygensCompletableFuture<>(null, context);
        CompletionStage<String> minimal = future.minimalCompletionStage();

        CompletionStage<Integer> thenApply = register(() -> minimal.thenApply(t -> {
            assertContext();
            return t.length();
        }));
        CompletionStage<Integer> thenApplyAsync = register(() -> minimal.thenApplyAsync(t -> {
            assertContext();
            return t.length();
        }));
        CompletionStage<Integer> thenApplyExplicit = register(() -> minimal.thenApplyAsync(t -> {
            assertContext();
            return t.length();
        }, async));

        AtomicReference<String> seenAccept = new AtomicReference<>();
        AtomicReference<String> seenAcceptAsync = new AtomicReference<>();
        AtomicReference<String> seenAcceptExplicit = new AtomicReference<>();
        CompletionStage<Void> thenAccept = register(() -> minimal.thenAccept(t -> {
            assertContext();
            seenAccept.set(t);
        }));
        CompletionStage<Void> thenAcceptAsync = register(() -> minimal.thenAcceptAsync(t -> {
            assertContext();
            seenAcceptAsync.set(t);
        }));
        CompletionStage<Void> thenAcceptExplicit = register(() -> minimal.thenAcceptAsync(t -> {
            assertContext();
            seenAcceptExplicit.set(t);
        }, async));

        AtomicBoolean ranRun = new AtomicBoolean();
        AtomicBoolean ranRunAsync = new AtomicBoolean();
        AtomicBoolean ranRunExplicit = new AtomicBoolean();
        CompletionStage<Void> thenRun = register(() -> minimal.thenRun(() -> {
            assertContext();
            ranRun.set(true);
        }));
        CompletionStage<Void> thenRunAsync = register(() -> minimal.thenRunAsync(() -> {
            assertContext();
            ranRunAsync.set(true);
        }));
        CompletionStage<Void> thenRunExplicit = register(() -> minimal.thenRunAsync(() -> {
            assertContext();
            ranRunExplicit.set(true);
        }, async));

        future.complete("hello");

        assertEquals(5, thenApply.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, thenApplyAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, thenApplyExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        thenAccept.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        thenAcceptAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        thenAcceptExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("hello", seenAccept.get());
        assertEquals("hello", seenAcceptAsync.get());
        assertEquals("hello", seenAcceptExplicit.get());
        thenRun.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        thenRunAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        thenRunExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(ranRun.get());
        assertTrue(ranRunAsync.get());
        assertTrue(ranRunExplicit.get());
    }

    @Test
    void composeHandleAndWhenCompleteDelegateWithTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = new HuygensCompletableFuture<>(null, context);
        CompletionStage<String> minimal = future.minimalCompletionStage();

        CompletionStage<Integer> thenCompose = register(() -> minimal.thenCompose(t -> {
            assertContext();
            return CompletableFuture.completedFuture(t.length());
        }));
        CompletionStage<Integer> thenComposeAsync = register(() -> minimal.thenComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture(t.length());
        }));
        CompletionStage<Integer> thenComposeExplicit = register(() -> minimal.thenComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture(t.length());
        }, async));

        CompletionStage<String> handle = register(() -> minimal.handle((t, e) -> {
            assertContext();
            return e == null ? t : "error";
        }));
        CompletionStage<String> handleAsync = register(() -> minimal.handleAsync((t, e) -> {
            assertContext();
            return e == null ? t : "error";
        }));
        CompletionStage<String> handleExplicit = register(() -> minimal.handleAsync((t, e) -> {
            assertContext();
            return e == null ? t : "error";
        }, async));

        AtomicReference<String> seenWhen = new AtomicReference<>();
        AtomicReference<String> seenWhenAsync = new AtomicReference<>();
        AtomicReference<String> seenWhenExplicit = new AtomicReference<>();
        CompletionStage<String> whenComplete = register(() -> minimal.whenComplete((t, e) -> {
            assertContext();
            seenWhen.set(t);
        }));
        CompletionStage<String> whenCompleteAsync = register(() -> minimal.whenCompleteAsync((t, e) -> {
            assertContext();
            seenWhenAsync.set(t);
        }));
        CompletionStage<String> whenCompleteExplicit = register(() -> minimal.whenCompleteAsync((t, e) -> {
            assertContext();
            seenWhenExplicit.set(t);
        }, async));

        future.complete("hello");

        assertEquals(5, thenCompose.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, thenComposeAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, thenComposeExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello", handle.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello", handleAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello", handleExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        whenComplete.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        whenCompleteAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        whenCompleteExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("hello", seenWhen.get());
        assertEquals("hello", seenWhenAsync.get());
        assertEquals("hello", seenWhenExplicit.get());
    }

    @Test
    void combineMethodsDelegateWithTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = new HuygensCompletableFuture<>(null, context);
        CompletionStage<String> minimal = future.minimalCompletionStage();
        CompletableFuture<String> other = CompletableFuture.completedFuture("!");

        CompletionStage<String> thenCombine = register(() -> minimal.thenCombine(other, (t, u) -> {
            assertContext();
            return t + u;
        }));
        CompletionStage<String> thenCombineAsync = register(() -> minimal.thenCombineAsync(other, (t, u) -> {
            assertContext();
            return t + u;
        }));
        CompletionStage<String> thenCombineExplicit = register(() -> minimal.thenCombineAsync(other, (t, u) -> {
            assertContext();
            return t + u;
        }, async));

        AtomicReference<String> seenBoth = new AtomicReference<>();
        AtomicReference<String> seenBothAsync = new AtomicReference<>();
        AtomicReference<String> seenBothExplicit = new AtomicReference<>();
        CompletionStage<Void> thenAcceptBoth = register(() -> minimal.thenAcceptBoth(other, (t, u) -> {
            assertContext();
            seenBoth.set(t + u);
        }));
        CompletionStage<Void> thenAcceptBothAsync = register(() -> minimal.thenAcceptBothAsync(other, (t, u) -> {
            assertContext();
            seenBothAsync.set(t + u);
        }));
        CompletionStage<Void> thenAcceptBothExplicit = register(() -> minimal.thenAcceptBothAsync(other, (t, u) -> {
            assertContext();
            seenBothExplicit.set(t + u);
        }, async));

        AtomicBoolean ranBoth = new AtomicBoolean();
        AtomicBoolean ranBothAsync = new AtomicBoolean();
        AtomicBoolean ranBothExplicit = new AtomicBoolean();
        CompletionStage<Void> runAfterBoth = register(() -> minimal.runAfterBoth(other, () -> {
            assertContext();
            ranBoth.set(true);
        }));
        CompletionStage<Void> runAfterBothAsync = register(() -> minimal.runAfterBothAsync(other, () -> {
            assertContext();
            ranBothAsync.set(true);
        }));
        CompletionStage<Void> runAfterBothExplicit = register(() -> minimal.runAfterBothAsync(other, () -> {
            assertContext();
            ranBothExplicit.set(true);
        }, async));

        future.complete("hello");

        assertEquals("hello!", thenCombine.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello!", thenCombineAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("hello!", thenCombineExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        thenAcceptBoth.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        thenAcceptBothAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        thenAcceptBothExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("hello!", seenBoth.get());
        assertEquals("hello!", seenBothAsync.get());
        assertEquals("hello!", seenBothExplicit.get());
        runAfterBoth.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        runAfterBothAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        runAfterBothExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(ranBoth.get());
        assertTrue(ranBothAsync.get());
        assertTrue(ranBothExplicit.get());
    }

    @Test
    void eitherMethodsDelegateWithTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = new HuygensCompletableFuture<>(null, context);
        CompletionStage<String> minimal = future.minimalCompletionStage();
        CompletableFuture<String> pending = new CompletableFuture<>();

        CompletionStage<Integer> applyToEither = register(() -> minimal.applyToEither(pending, t -> {
            assertContext();
            return t.length();
        }));
        CompletionStage<Integer> applyToEitherAsync = register(() -> minimal.applyToEitherAsync(pending, t -> {
            assertContext();
            return t.length();
        }));
        CompletionStage<Integer> applyToEitherExplicit = register(() -> minimal.applyToEitherAsync(pending, t -> {
            assertContext();
            return t.length();
        }, async));

        AtomicReference<String> seenEither = new AtomicReference<>();
        AtomicReference<String> seenEitherAsync = new AtomicReference<>();
        AtomicReference<String> seenEitherExplicit = new AtomicReference<>();
        CompletionStage<Void> acceptEither = register(() -> minimal.acceptEither(pending, t -> {
            assertContext();
            seenEither.set(t);
        }));
        CompletionStage<Void> acceptEitherAsync = register(() -> minimal.acceptEitherAsync(pending, t -> {
            assertContext();
            seenEitherAsync.set(t);
        }));
        CompletionStage<Void> acceptEitherExplicit = register(() -> minimal.acceptEitherAsync(pending, t -> {
            assertContext();
            seenEitherExplicit.set(t);
        }, async));

        AtomicBoolean ranEither = new AtomicBoolean();
        AtomicBoolean ranEitherAsync = new AtomicBoolean();
        AtomicBoolean ranEitherExplicit = new AtomicBoolean();
        CompletionStage<Void> runAfterEither = register(() -> minimal.runAfterEither(pending, () -> {
            assertContext();
            ranEither.set(true);
        }));
        CompletionStage<Void> runAfterEitherAsync = register(() -> minimal.runAfterEitherAsync(pending, () -> {
            assertContext();
            ranEitherAsync.set(true);
        }));
        CompletionStage<Void> runAfterEitherExplicit = register(() -> minimal.runAfterEitherAsync(pending, () -> {
            assertContext();
            ranEitherExplicit.set(true);
        }, async));

        future.complete("hello");

        assertEquals(5, applyToEither.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, applyToEitherAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(5, applyToEitherExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        acceptEither.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        acceptEitherAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        acceptEitherExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("hello", seenEither.get());
        assertEquals("hello", seenEitherAsync.get());
        assertEquals("hello", seenEitherExplicit.get());
        runAfterEither.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        runAfterEitherAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        runAfterEitherExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue(ranEither.get());
        assertTrue(ranEitherAsync.get());
        assertTrue(ranEitherExplicit.get());
    }

    @Test
    void exceptionalMethodsDelegateWithTheCapturedContext() throws Exception {
        HuygensCompletableFuture<String> future = new HuygensCompletableFuture<>(null, context);
        CompletionStage<String> minimal = future.minimalCompletionStage();

        CompletionStage<String> exceptionally = register(() -> minimal.exceptionally(t -> {
            assertContext();
            return "recovered";
        }));
        CompletionStage<String> exceptionallyAsync = register(() -> minimal.exceptionallyAsync(t -> {
            assertContext();
            return "recovered";
        }));
        CompletionStage<String> exceptionallyExplicit = register(() -> minimal.exceptionallyAsync(t -> {
            assertContext();
            return "recovered";
        }, async));
        CompletionStage<String> compose = register(() -> minimal.exceptionallyCompose(t -> {
            assertContext();
            return CompletableFuture.completedFuture("recovered");
        }));
        CompletionStage<String> composeAsync = register(() -> minimal.exceptionallyComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture("recovered");
        }));
        CompletionStage<String> composeExplicit = register(() -> minimal.exceptionallyComposeAsync(t -> {
            assertContext();
            return CompletableFuture.completedFuture("recovered");
        }, async));

        future.completeExceptionally(new IllegalStateException("boom"));

        assertEquals("recovered", exceptionally.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", exceptionallyAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", exceptionallyExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", compose.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", composeAsync.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("recovered", composeExplicit.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }
}
