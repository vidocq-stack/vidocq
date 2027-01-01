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

import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedTask;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Map;

/**
 * The {@link LastExecution} of a trigger-based task of Huygens: an immutable snapshot
 * of the last run, passed to the {@link jakarta.enterprise.concurrent.Trigger} when it
 * computes the next run time or decides whether a run should be skipped. The identity
 * name is the {@link ManagedTask#IDENTITY_NAME} execution property of the task, when
 * the task implements {@link ManagedTask}; the result is the value of the last run, or
 * {@code null} for a {@link Runnable} or a skipped run. The run start and run end are
 * {@code null} when the run was skipped or never started.
 */
public final class HuygensLastExecution implements LastExecution {

    private final String identityName;
    private final Object result;
    private final ZonedDateTime scheduledStart;
    private final ZonedDateTime runStart;
    private final ZonedDateTime runEnd;

    public HuygensLastExecution(Object task, Object result, Date scheduledStart, Date runStart, Date runEnd) {
        this.identityName = identityNameOf(task);
        this.result = result;
        this.scheduledStart = toZoned(scheduledStart);
        this.runStart = toZoned(runStart);
        this.runEnd = toZoned(runEnd);
    }

    /** The {@link ManagedTask#IDENTITY_NAME} execution property of the task, or null. */
    private static String identityNameOf(Object task) {
        if (task instanceof ManagedTask managed) {
            Map<String, String> properties = managed.getExecutionProperties();
            if (properties != null) {
                return properties.get(ManagedTask.IDENTITY_NAME);
            }
        }
        return null;
    }

    private static ZonedDateTime toZoned(Date date) {
        return date != null ? date.toInstant().atZone(ZoneId.systemDefault()) : null;
    }

    @Override
    public String getIdentityName() {
        return identityName;
    }

    @Override
    public Object getResult() {
        return result;
    }

    @Override
    public ZonedDateTime getScheduledStart(ZoneId zone) {
        return scheduledStart.withZoneSameInstant(zone);
    }

    @Override
    public ZonedDateTime getRunStart(ZoneId zone) {
        return runStart != null ? runStart.withZoneSameInstant(zone) : null;
    }

    @Override
    public ZonedDateTime getRunEnd(ZoneId zone) {
        return runEnd != null ? runEnd.withZoneSameInstant(zone) : null;
    }
}
