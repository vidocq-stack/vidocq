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
package io.vidocq.transport.chappe.api.internal;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The ration of the WARNING lines of one kind of log line: {@value #BURST} at once, then one per second. What a client
 * can make the server log at will is written at WARNING within the ration, and at DEBUG only past it. Thread-safe.
 */
public final class LogRation {

    /** The WARNING lines written at once before the ration applies. */
    public static final int BURST = 10;

    /** The time that earns one more WARNING line, up to {@link #BURST}. */
    private static final long REFILL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final LongSupplier clock;
    private long allowance = BURST;
    private long refilledAt;
    private long unreported;

    public LogRation(LongSupplier clock) {
        this.clock = clock;
        this.refilledAt = clock.getAsLong();
    }

    /**
     * Takes one WARNING line from the allowance: the lines logged at DEBUG only since the last one, or {@code -1}
     * when the allowance is spent, and this line is counted instead.
     */
    public synchronized long take() {
        long now = clock.getAsLong();
        long earned = (now - refilledAt) / REFILL_NANOS;
        if (earned > 0) {
            allowance = Math.min(BURST, allowance + earned);
            refilledAt = allowance == BURST ? now : refilledAt + earned * REFILL_NANOS;
        }
        if (allowance == 0) {
            unreported++;
            return -1;
        }
        allowance--;
        long skipped = unreported;
        unreported = 0;
        return skipped;
    }
}
