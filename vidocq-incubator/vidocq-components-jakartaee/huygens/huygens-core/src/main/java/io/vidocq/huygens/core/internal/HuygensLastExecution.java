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
package io.vidocq.huygens.core.internal;

import jakarta.enterprise.concurrent.LastExecution;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * H3 (PLAN.md): the {@link LastExecution} handed to a {@code Trigger} after each run of a
 * scheduled task — identity name (from the {@code ManagedTask} execution properties),
 * result, and the scheduled/actual start and end times.
 */
final class HuygensLastExecution implements LastExecution {

    private final String identityName;
    private final Object result;
    private final long scheduledStartMillis;
    private final long runStartMillis;
    private final long runEndMillis;

    HuygensLastExecution(String identityName, Object result, long scheduledStartMillis,
            long runStartMillis, long runEndMillis) {
        this.identityName = identityName;
        this.result = result;
        this.scheduledStartMillis = scheduledStartMillis;
        this.runStartMillis = runStartMillis;
        this.runEndMillis = runEndMillis;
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
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(scheduledStartMillis), zone);
    }

    @Override
    public ZonedDateTime getRunStart(ZoneId zone) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(runStartMillis), zone);
    }

    @Override
    public ZonedDateTime getRunEnd(ZoneId zone) {
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(runEndMillis), zone);
    }
}
