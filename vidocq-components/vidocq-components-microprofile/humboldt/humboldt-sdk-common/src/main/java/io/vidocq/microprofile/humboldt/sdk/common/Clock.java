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
package io.vidocq.microprofile.humboldt.sdk.common;

import java.time.Instant;

/**
 * Time source used by the Humboldt SDK to timestamp spans, metrics, and logs.
 *
 * <p>Two distinct clocks:</p>
 * <ul>
 *   <li>{@link #now()} — wall clock in nanoseconds since the UTC epoch,
 *       used for timestamps of published spans/metrics/logs;</li>
 *   <li>{@link #nanoTime()} — monotonic clock in nanoseconds, used to
 *       measure durations (immune to NTP time jumps).</li>
 * </ul>
 */
public interface Clock {

    /**
     * @return the default system clock.
     */
    static Clock system() {
        return SystemClock.INSTANCE;
    }

    /**
     * @return the current instant in nanoseconds since the UTC epoch.
     */
    long now();

    /**
     * @return a monotonic counter in nanoseconds, see {@link System#nanoTime()}.
     */
    long nanoTime();

    final class SystemClock implements Clock {

        static final SystemClock INSTANCE = new SystemClock();

        @Override
        public long now() {
            Instant n = Instant.now();
            return Math.multiplyExact(n.getEpochSecond(), 1_000_000_000L) + n.getNano();
        }

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    }
}
