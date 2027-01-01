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

import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.CronTrigger;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import org.junit.jupiter.api.Test;

class HuygensTriggerFutureTest {

    @Test
    void aRunEndingBeforeItsInstantDoesNotScheduleThatInstantAgain() {
        Date scheduled = new Date(1_798_808_077_000L);
        // The timer fired 2 ms early: the wall clock has not reached the instant yet.
        Date end = HuygensTriggerFuture.endOf(scheduled, new Date(scheduled.getTime() - 2));
        CronTrigger everySecond = new CronTrigger("* * * * * *", ZoneId.of("UTC"));

        ZonedDateTime next = everySecond.getNextRunTime(
                new HuygensLastExecution(new Object(), null, scheduled, scheduled, end),
                scheduled.toInstant().atZone(ZoneId.of("UTC")));

        assertTrue(next.toInstant().isAfter(scheduled.toInstant()), "same instant again: " + next);
    }
}
