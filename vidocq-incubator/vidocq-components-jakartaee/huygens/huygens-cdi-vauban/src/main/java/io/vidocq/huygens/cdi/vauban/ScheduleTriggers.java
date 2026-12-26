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

import jakarta.enterprise.concurrent.CronTrigger;
import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.Schedule;
import jakarta.enterprise.concurrent.Trigger;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;

/**
 * Maps {@code @Asynchronous(runAt = @Schedule(...))} to the spec's {@link Trigger}
 * (H4, PLAN.md): fluent fields or a cron expression to {@link CronTrigger},
 * {@code skipIfLateBy} as a skipping wrapper, and several schedules composed
 * into the closest next run time (spec javadoc of {@code @Asynchronous.runAt}).
 */
final class ScheduleTriggers {

    private ScheduleTriggers() {
    }

    static Trigger toTrigger(Schedule schedule) {
        if (schedule.skipIfLateBy() <= 0) {
            throw new IllegalArgumentException(
                    "skipIfLateBy must be greater than 0 (spec javadoc): " + schedule.skipIfLateBy());
        }
        ZoneId zone = schedule.zone().isEmpty() ? ZoneId.systemDefault() : ZoneId.of(schedule.zone());
        CronTrigger cron = schedule.cron().isEmpty()
                ? new CronTrigger(zone)
                : new CronTrigger(schedule.cron(), zone);
        if (schedule.cron().isEmpty()) {
            // The fluent constructor defaults match the annotation defaults (seconds,
            // minutes and hours to 0, the remaining fields to *), so hours, minutes
            // and seconds always apply and only non-empty lists overwrite the rest.
            cron.hours(schedule.hours()).minutes(schedule.minutes()).seconds(schedule.seconds());
            if (schedule.months().length > 0) {
                cron.months(schedule.months());
            }
            if (schedule.daysOfMonth().length > 0) {
                cron.daysOfMonth(schedule.daysOfMonth());
            }
            if (schedule.daysOfWeek().length > 0) {
                cron.daysOfWeek(schedule.daysOfWeek());
            }
        }
        return withSkipIfLateBy(cron, schedule.skipIfLateBy());
    }

    /** Several schedules: the next run is the closest future time across them (spec javadoc). */
    static Trigger composite(List<Trigger> triggers) {
        return new Trigger() {
            @Override
            public Date getNextRunTime(LastExecution lastExecution, Date taskScheduledTime) {
                Date best = null;
                for (Trigger trigger : triggers) {
                    Date next = trigger.getNextRunTime(lastExecution, taskScheduledTime);
                    if (next != null && (best == null || next.before(best))) {
                        best = next;
                    }
                }
                return best;
            }

            @Override
            public boolean skipRun(LastExecution lastExecution, Date scheduledRunTime) {
                // Skip only when every schedule skips this time.
                for (Trigger trigger : triggers) {
                    if (!trigger.skipRun(lastExecution, scheduledRunTime)) {
                        return false;
                    }
                }
                return true;
            }
        };
    }

    /** Skips a run that would start later than {@code skipIfLateBy} seconds after its scheduled time. */
    private static Trigger withSkipIfLateBy(Trigger delegate, long skipIfLateBySeconds) {
        return new Trigger() {
            @Override
            public Date getNextRunTime(LastExecution lastExecution, Date taskScheduledTime) {
                return delegate.getNextRunTime(lastExecution, taskScheduledTime);
            }

            @Override
            public boolean skipRun(LastExecution lastExecution, Date scheduledRunTime) {
                if (delegate.skipRun(lastExecution, scheduledRunTime)) {
                    return true;
                }
                return System.currentTimeMillis() - scheduledRunTime.getTime() > skipIfLateBySeconds * 1000L;
            }
        };
    }
}
