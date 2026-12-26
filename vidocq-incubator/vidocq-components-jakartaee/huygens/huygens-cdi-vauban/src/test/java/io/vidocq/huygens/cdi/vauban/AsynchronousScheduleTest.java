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
package io.vidocq.huygens.cdi.vauban;

import io.vidocq.vauban.core.container.VaubanContainer;
import jakarta.enterprise.concurrent.Asynchronous;
import jakarta.enterprise.concurrent.Schedule;
import jakarta.enterprise.context.ApplicationScoped;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * H4 (PLAN.md): {@code @Asynchronous(runAt = ...)} end to end on a real Vauban
 * container — the method runs at the scheduled times until it returns a
 * non-null result, which completes the single future of all executions and
 * stops the schedule (spec javadoc of {@code @Asynchronous.runAt}).
 */
class AsynchronousScheduleTest {

    @Test
    void a_scheduled_method_repeats_until_it_returns_a_result() throws Exception {
        try (var container = VaubanContainer.builder()
                .addBeanClass(HuygensCdiExtension.class)
                .addBeanClass(ScheduledBean.class)
                .build()) {
            var bean = container.select(ScheduledBean.class);
            ScheduledBean.RUNS.set(0);
            ScheduledBean.extraRun = new CountDownLatch(1);

            CompletableFuture<String> future = bean.counted();

            assertEquals("done-2", future.get(15, TimeUnit.SECONDS),
                    "the second execution returned a result: the future completes with it");
            assertEquals(2, ScheduledBean.RUNS.get());
            assertFalse(ScheduledBean.extraRun.await(3, TimeUnit.SECONDS),
                    "the schedule stopped after the non-null return: no third run within 3 seconds");
        }
    }

    /** A bean whose {@code @Asynchronous} method runs every 2 seconds until it returns a result. */
    @ApplicationScoped
    public static class ScheduledBean {

        static final AtomicInteger RUNS = new AtomicInteger();
        static volatile CountDownLatch extraRun = new CountDownLatch(1);

        @Asynchronous(runAt = @Schedule(cron = "*/2 * * * * *"))
        public CompletableFuture<String> counted() {
            int run = RUNS.incrementAndGet();
            if (run >= 3) {
                extraRun.countDown();
            }
            if (run >= 2) {
                return Asynchronous.Result.complete("done-" + run);
            }
            return null; // continue at the next scheduled time (spec javadoc)
        }
    }
}
