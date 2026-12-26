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
package io.vidocq.runtime.it.huygens;

import io.vidocq.runtime.junit.VidocqApplication;
import io.vidocq.runtime.junit.VidocqResponse;
import io.vidocq.runtime.junit.VidocqTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code runAt} schedule of {@link TickBean}, in real time: tagged {@code long} because it waits on
 * the wall clock, so the default build skips it ({@code -Plong} runs it).
 */
@VidocqTest
@Tag("long")
class ConcurrencyLongTest {

    private static final long WAIT_MILLIS = 2200;

    @Test
    void theRunAtScheduleRepeatsEverySecond(VidocqApplication application) {
        VidocqResponse started = application.get("/api/concurrency/ticks/start");
        assertEquals(200, started.status(), application.log());

        int first = ticks(application);
        waitUntil(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS));
        int second = ticks(application);

        assertTrue(second > first, "the schedule did not repeat: " + first + " tick(s), then " + second);
    }

    private static int ticks(VidocqApplication application) {
        VidocqResponse response = application.get("/api/concurrency/ticks");
        assertEquals(200, response.status(), application.log());
        return Integer.parseInt(response.body());
    }

    /** Waits on the wall clock without holding a monitor: parkNanos can return early, so loop until the deadline. */
    private static void waitUntil(long deadlineNanos) {
        long remaining;
        while ((remaining = deadlineNanos - System.nanoTime()) > 0) {
            LockSupport.parkNanos(remaining);
        }
    }
}
