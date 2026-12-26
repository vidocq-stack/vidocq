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

import jakarta.enterprise.concurrent.Asynchronous;
import jakarta.enterprise.concurrent.Schedule;
import jakarta.enterprise.concurrent.Trigger;
import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H4 (PLAN.md): the mapping of {@code @Asynchronous(runAt = @Schedule(...))} to
 * the spec's {@link Trigger} — fluent fields and cron expressions to
 * {@code CronTrigger}, {@code skipIfLateBy} as a skipping wrapper, and several
 * schedules composed into the closest next run time (spec javadoc).
 */
class ScheduleTriggersTest {

    @Asynchronous(runAt = @Schedule(hours = 8, minutes = 30))
    private static class EarlyMorning {
    }

    @Asynchronous(runAt = @Schedule(cron = "0 30 10 * * *"))
    private static class CronTenThirty {
    }

    @Asynchronous(runAt = @Schedule(hours = 8, skipIfLateBy = 60))
    private static class LateSkipping {
    }

    @Asynchronous(runAt = @Schedule(hours = 8, skipIfLateBy = 0))
    private static class InvalidSkip {
    }

    @Asynchronous(runAt = {@Schedule(hours = 8), @Schedule(hours = 20)})
    private static class TwiceADay {
    }

    private static Schedule scheduleOf(Class<?> fixture) {
        return fixture.getAnnotation(Asynchronous.class).runAt()[0];
    }

    private static ZonedDateTime nextRun(Trigger trigger) {
        Date next = trigger.getNextRunTime(null, new Date());
        return next.toInstant().atZone(java.time.ZoneId.systemDefault());
    }

    @Test
    void fluent_fields_map_to_the_next_run_time() {
        ZonedDateTime next = nextRun(ScheduleTriggers.toTrigger(scheduleOf(EarlyMorning.class)));

        assertEquals(8, next.getHour());
        assertEquals(30, next.getMinute());
        assertEquals(0, next.getSecond());
    }

    @Test
    void a_cron_expression_maps_to_the_next_run_time() {
        ZonedDateTime next = nextRun(ScheduleTriggers.toTrigger(scheduleOf(CronTenThirty.class)));

        assertEquals(10, next.getHour());
        assertEquals(30, next.getMinute());
        assertEquals(0, next.getSecond());
    }

    @Test
    void skip_if_late_by_skips_a_run_that_starts_too_late() {
        Trigger trigger = ScheduleTriggers.toTrigger(scheduleOf(LateSkipping.class));

        assertTrue(trigger.skipRun(null, new Date(System.currentTimeMillis() - 120_000)),
                "two minutes late with a 60-second threshold: skipped");
        assertFalse(trigger.skipRun(null, new Date()), "on time: not skipped");
    }

    @Test
    void a_non_positive_skip_if_late_by_is_refused() {
        Schedule invalid = scheduleOf(InvalidSkip.class);
        assertThrows(IllegalArgumentException.class,
                () -> ScheduleTriggers.toTrigger(invalid),
                "skipIfLateBy must be greater than 0 (spec javadoc)");
    }

    @Test
    void several_schedules_compose_into_the_closest_next_run() {
        Schedule[] schedules = TwiceADay.class.getAnnotation(Asynchronous.class).runAt();
        Trigger first = ScheduleTriggers.toTrigger(schedules[0]);
        Trigger second = ScheduleTriggers.toTrigger(schedules[1]);
        Trigger composite = ScheduleTriggers.composite(List.of(first, second));

        Date expected = min(first.getNextRunTime(null, new Date()), second.getNextRunTime(null, new Date()));
        assertEquals(expected, composite.getNextRunTime(null, new Date()),
                "the closest future time across the schedules (spec javadoc)");
    }

    private static Date min(Date a, Date b) {
        return a.before(b) ? a : b;
    }
}
