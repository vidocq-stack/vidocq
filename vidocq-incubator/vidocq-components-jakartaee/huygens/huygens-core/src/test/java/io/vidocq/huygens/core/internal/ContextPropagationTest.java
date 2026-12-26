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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * H2 (PLAN.md): thread context capture at submission and propagation to the
 * execution thread, around the spec SPI {@code jakarta.enterprise.concurrent.spi}.
 */
class ContextPropagationTest {

    private static final long TIMEOUT_SECONDS = 5;

    private static HuygensManagedExecutorService executorWith(RecordingThreadContextProvider provider) {
        return new HuygensManagedExecutorService(ContextCapture.of(List.of(provider)));
    }

    @Test
    void submittedTasksRunWithTheSubmittingThreadsContext() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            provider.state.set("alice");
            String seen = executor.submit(provider.state::get).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("alice", seen, "the task must see the submitter's context");
            assertEquals("alice", provider.state.get(), "the submitting thread is left untouched");
        }
    }

    @Test
    void executedTasksRunWithTheSubmittingThreadsContext() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            provider.state.set("alice");
            var seen = new java.util.concurrent.atomic.AtomicReference<String>();
            var latch = new CountDownLatch(1);
            executor.execute(() -> {
                seen.set(provider.state.get());
                latch.countDown();
            });
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("alice", seen.get());
        }
    }

    @Test
    void supplyAsyncPropagatesTheSubmittingThreadsContext() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            provider.state.set("alice");
            String seen = executor.supplyAsync(provider.state::get).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("alice", seen);
        }
    }

    @Test
    void dependentStagesRunUnderTheContextOfTheirCreation() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var source = new CompletableFuture<String>();
            provider.state.set("alice");
            // the stage is created now, while the context is "alice"…
            var dependent = executor.copy(source)
                    .thenApplyAsync(s -> provider.state.get() + ":" + s);
            // …and completed later, after the context has changed
            provider.state.set("bob");
            source.complete("x");
            assertEquals("alice:x", dependent.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "a stage runs under the context of the code that creates it, not of the completer");
        }
    }

    @Test
    void inlineDependentStagesRunUnderTheContextOfTheirCreation() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            CompletableFuture<String> source = executor.newIncompleteFuture();
            provider.state.set("alice");
            // The stage is created now, while the context is "alice"…
            var dependent = source.thenApply(s -> provider.state.get() + ":" + s);
            // …and completed later, after the context has changed
            provider.state.set("bob");
            source.complete("x");
            assertEquals("alice:x", dependent.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "an inline stage runs under the context of the code that creates it, not of the completer");
        }
    }

    @Test
    void inlineDependentStagesApplyTheDefinitionsTreatments() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var treatments = Map.of(RecordingThreadContextProvider.TYPE, ContextTreatment.CLEARED);
        try (var executor = new HuygensManagedExecutorService(ContextCapture.of(List.of(provider)), treatments)) {
            CompletableFuture<String> source = executor.newIncompleteFuture();
            provider.state.set("alice");
            var dependent = source.thenApply(s -> provider.state.get() + ":" + s);
            provider.state.set("bob");
            source.complete("x");
            assertEquals("null:x", dependent.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "a context type the definition clears runs cleared, whatever the creation context was");
        }
    }

    @Test
    void preContextualizedStageActionsKeepTheirOwnContext() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            provider.state.set("ctx");
            var function = executor.getContextService().contextualFunction((String s) -> provider.state.get() + ":" + s);
            provider.state.set("alice");
            CompletableFuture<String> source = executor.newIncompleteFuture();
            var dependent = source.thenApply(function);
            provider.state.set("bob");
            source.complete("x");
            assertEquals("ctx:x", dependent.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "a pre-contextualized action runs with its own captured context");
        }
    }

    @Test
    void completionStageActionsRejectManagedTasks() {
        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            CompletableFuture<String> source = executor.newIncompleteFuture();
            Function<String, String> managedTask = new ManagedFunction();
            // Spec javadoc of ManagedExecutorService: completion stages backed by a managed
            // executor raise IllegalArgumentException for an action that implements ManagedTask.
            assertThrows(IllegalArgumentException.class, () -> source.thenApply(managedTask));
            assertThrows(IllegalArgumentException.class, () -> source.thenApplyAsync(managedTask));
        }
    }

    /** A stage action that is also a {@link ManagedTask}: the spec refuses it. */
    private static final class ManagedFunction implements Function<String, String>, ManagedTask {
        @Override
        public String apply(String s) {
            return s;
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return null;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    @Test
    void theDefaultResourcesClearTheTransactionContextAndPropagateTheRest() throws Exception {
        // Spec defaults of @ContextServiceDefinition: cleared = {TRANSACTION},
        // propagated = {ALL_REMAINING}, unchanged = {} — the transaction context is
        // cleared, every other context type is propagated.
        var txProvider = new RecordingThreadContextProvider(jakarta.enterprise.concurrent.ContextServiceDefinition.TRANSACTION,
                new java.util.ArrayList<>());
        var otherProvider = new RecordingThreadContextProvider("Other", new java.util.ArrayList<>());
        try (var executor = io.vidocq.huygens.core.Huygens.defaultManagedExecutorService(
                List.of(txProvider, otherProvider))) {
            txProvider.state.set("active-tx");
            otherProvider.state.set("app");
            String seen = executor.submit(() -> txProvider.state.get() + "|" + otherProvider.state.get())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("null|app", seen,
                    "the default resources clear the Transaction context and propagate the rest");
        }
    }

    @Test
    void preContextualizedTasksAreNotWrappedAgain() throws Exception {        var provider = new RecordingThreadContextProvider();
        try (var executor = executorWith(provider)) {
            var service = executor.getContextService();
            provider.state.set("alice");
            var seen = new java.util.concurrent.atomic.AtomicReference<String>();
            var latch = new CountDownLatch(1);
            var contextual = service.contextualRunnable(() -> {
                seen.set(provider.state.get());
                latch.countDown();
            });
            provider.state.set("bob");
            // direct submission of the pre-contextualized action: it must keep its own
            // captured context and must not be re-captured with the submitter's
            executor.execute(contextual);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("alice", seen.get(), "a pre-contextualized action keeps its own context");
            assertTrue(provider.events.stream().noneMatch(e -> e.equals("capture=bob")),
                    "the executor must not capture again around a pre-contextualized action: "
                            + provider.events);
        }
    }

    @Test
    void restorersAreEndedInReverseOrderExactlyOnce() throws Exception {
        var events = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        var first = new RecordingThreadContextProvider("First", events);
        var second = new RecordingThreadContextProvider("Second", events);
        try (var executor = new HuygensManagedExecutorService(ContextCapture.of(List.of(first, second)))) {
            first.state.set("A");
            second.state.set("B");
            executor.submit(() -> null).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        int beginFirst = events.indexOf("begin=A");
        int beginSecond = events.indexOf("begin=B");
        int endSecond = events.indexOf("end=B");
        int endFirst = events.indexOf("end=A");
        assertTrue(beginFirst >= 0 && beginSecond >= 0 && endSecond >= 0 && endFirst >= 0,
                "all four events must be recorded: " + events);
        assertTrue(beginFirst < beginSecond, "begins follow provider order: " + events);
        assertTrue(beginSecond < endSecond && endSecond < endFirst,
                "ends are in reverse order, after all begins: " + events);
        assertEquals(1, events.stream().filter(e -> e.equals("end=A")).count(),
                "endContext exactly once for the first provider: " + events);
        assertEquals(1, events.stream().filter(e -> e.equals("end=B")).count(),
                "endContext exactly once for the second provider: " + events);
    }

    @Test
    void twoProvidersOfTheSameTypeAreAnError() {
        var events = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        var provider = new RecordingThreadContextProvider("Same", events);
        var duplicate = new RecordingThreadContextProvider("Same", events);
        List<ThreadContextProvider> providers = List.of(provider, duplicate);
        assertThrows(IllegalStateException.class, () -> ContextCapture.of(providers));
    }
}
