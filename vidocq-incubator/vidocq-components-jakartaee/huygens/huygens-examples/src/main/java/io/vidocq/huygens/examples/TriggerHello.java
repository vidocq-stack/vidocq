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
package io.vidocq.huygens.examples;

import io.vidocq.huygens.core.Huygens;
import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.Trigger;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Schedules a task on a {@link Trigger}: the trigger computes the next run time from the
 * last execution and returns {@code null} to stop the repetition.
 */
@SuppressWarnings({"java:S106", "java:S1172"}) // an example: it prints to the console, and main() has its fixed signature
public final class TriggerHello {

    private static final int MAX_RUNS = 3;

    private TriggerHello() {
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("runs: " + runWithTrigger());
    }

static int runWithTrigger() throws InterruptedException {
        ManagedScheduledExecutorService scheduler = Huygens.defaultManagedScheduledExecutorService();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch threeRuns = new CountDownLatch(MAX_RUNS);
            Trigger trigger = new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecution, Date taskScheduledTime) {
                    // null lastExecution: the task has not run yet; null returned after
                    // MAX_RUNS runs: no further execution, the repetition stops.
                    if (lastExecution != null && runs.get() >= MAX_RUNS) {
                        return null;
                    }
                    return new Date(System.currentTimeMillis() + 50);
                }

                @Override
                public boolean skipRun(LastExecution lastExecution, Date scheduledRunTime) {
                    return false;
                }
            };
            scheduler.schedule(() -> {
                runs.incrementAndGet();
                threeRuns.countDown();
            }, trigger);
            if (!threeRuns.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the trigger did not run three times in 5 s");
            }
            return runs.get();
        } finally {
            Huygens.shutdownManagedScheduledExecutorService(scheduler);
        }
    }
}
