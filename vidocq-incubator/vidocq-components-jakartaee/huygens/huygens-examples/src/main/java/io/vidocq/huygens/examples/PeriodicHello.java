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
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs a periodic task at a fixed rate until it is cancelled. */
@SuppressWarnings({"java:S106", "java:S1172"}) // an example: it prints to the console, and main() has its fixed signature
public final class PeriodicHello {

    private PeriodicHello() {
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("runs: " + runUntilCancelled());
    }

static int runUntilCancelled() throws InterruptedException {
        ManagedScheduledExecutorService scheduler = Huygens.defaultManagedScheduledExecutorService();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch threeRuns = new CountDownLatch(3);
            ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
                runs.incrementAndGet();
                threeRuns.countDown();
            }, 0, 50, TimeUnit.MILLISECONDS);
            if (!threeRuns.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the schedule did not run three times in 5 s");
            }
            future.cancel(false);
            return runs.get();
        } finally {
            Huygens.shutdownManagedScheduledExecutorService(scheduler);
        }
    }
}
