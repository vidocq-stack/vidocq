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
package io.vidocq.microprofile.heisenberg.internal;

import org.eclipse.microprofile.faulttolerance.Asynchronous;
import org.eclipse.microprofile.faulttolerance.Bulkhead;
import org.eclipse.microprofile.faulttolerance.Timeout;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An {@code @Asynchronous @Bulkhead} call holds its permit until the stage it returned completes, even when
 * {@code @Timeout} has stopped waiting for it: the work goes on, so the concurrency cap must still count it.
 */
class BulkheadAsyncStagePermitTest {

    private static final long WAIT_SECONDS = 10;

    static class Bean {
        @Asynchronous
        @Timeout(value = 150, unit = ChronoUnit.MILLIS)
        @Bulkhead(value = 1, waitingTaskQueue = 1)
        CompletionStage<String> slow() {
            return new CompletableFuture<>();
        }
    }

    /** One semaphore of permits and one of waiting places, as the container's registry keeps them. */
    private final BulkheadStateRegistry bulkheads = new BulkheadStateRegistry() {
        private final Semaphore permits = new Semaphore(1, true);
        private final Semaphore waiting = new Semaphore(1, true);

        @Override
        public Semaphore getSemaphore(String beanClass, String methodName, int size) {
            return permits;
        }

        @Override
        public BulkheadState getAsyncState(String beanClass, String methodName, int size, int waitingTaskQueue) {
            return new BulkheadState(permits, waiting);
        }
    };

    @SuppressWarnings("unchecked")
    private CompletionStage<Object> call(PolicyComposer.Invocation invocation) throws Exception {
        Method method = Bean.class.getDeclaredMethod("slow");
        return (CompletionStage<Object>) PolicyComposer.invoke(invocation, new Bean(), method, null, null, bulkheads);
    }

    @Test
    void the_permit_stays_taken_while_the_stage_runs_after_the_timeout_and_is_given_back_when_it_completes()
            throws Exception {
        CompletableFuture<String> stillRunning = new CompletableFuture<>();
        AtomicInteger started = new AtomicInteger();

        // The first call times out while its stage is still running.
        CompletionStage<Object> first = call(() -> {
            started.incrementAndGet();
            return stillRunning;
        });
        ExecutionException timedOut = assertThrows(ExecutionException.class,
                () -> first.toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, timedOut.getCause());

        // The permit is still taken: the second call does not start, it waits for one and times out in its turn.
        CompletionStage<Object> second = call(() -> {
            started.incrementAndGet();
            return CompletableFuture.completedFuture("second");
        });
        assertThrows(ExecutionException.class, () -> second.toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, started.get(), "the bulkhead of one let a second call run beside a stage that is still running");

        // Once the stage completes, the permit is back.
        stillRunning.complete("done");
        CompletionStage<Object> third = call(() -> {
            started.incrementAndGet();
            return CompletableFuture.completedFuture("third");
        });
        assertEquals("third", third.toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(2, started.get());
    }
}
