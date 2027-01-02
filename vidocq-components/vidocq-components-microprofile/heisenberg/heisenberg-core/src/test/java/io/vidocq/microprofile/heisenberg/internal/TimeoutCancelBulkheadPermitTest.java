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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.faulttolerance.Asynchronous;
import org.eclipse.microprofile.faulttolerance.Bulkhead;
import org.eclipse.microprofile.faulttolerance.Timeout;
import org.junit.jupiter.api.Test;

/**
 * Cancelling the future of an {@code @Asynchronous @Timeout @Bulkhead} call with {@code cancel(true)} interrupts the
 * thread that runs the method, not only the worker that waits for it: the method stops, and the bulkhead permit it
 * held comes back.
 */
class TimeoutCancelBulkheadPermitTest {

    private static final long WAIT_SECONDS = 10;

    static class Bean {
        @Asynchronous
        @Timeout(value = 60, unit = ChronoUnit.SECONDS)
        @Bulkhead(value = 1, waitingTaskQueue = 1)
        CompletionStage<String> guarded() {
            return CompletableFuture.completedFuture("unused");
        }
    }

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
        Method method = Bean.class.getDeclaredMethod("guarded");
        return (CompletionStage<Object>) PolicyComposer.invoke(invocation, new Bean(), method, null, null, bulkheads);
    }

    @Test
    void cancelWithInterruptStopsTheMethodAndGivesTheBulkheadPermitBack() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CompletionStage<Object> first = call(() -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException _) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.completedFuture("stopped");
        });
        assertTrue(started.await(WAIT_SECONDS, TimeUnit.SECONDS));

        assertTrue(first.toCompletableFuture().cancel(true));

        assertTrue(interrupted.await(WAIT_SECONDS, TimeUnit.SECONDS),
                "the thread that runs the method must be interrupted, not only the worker that waits for it");
        CompletionStage<Object> second = call(() -> CompletableFuture.completedFuture("second"));
        assertEquals("second", second.toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS),
                "the bulkhead permit of the cancelled call must be back");
    }
}
