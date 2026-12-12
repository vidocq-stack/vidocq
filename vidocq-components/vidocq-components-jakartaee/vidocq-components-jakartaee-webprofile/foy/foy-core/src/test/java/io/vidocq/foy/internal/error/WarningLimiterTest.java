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
package io.vidocq.foy.internal.error;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WarningLimiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final WarningLimiter limiter = new WarningLimiter(now::get);

    @Test
    void oneWarningPerKeyAndPeriodWithTheCountHeldBack() {
        assertEquals(0, limiter.admit("a"));
        assertEquals(-1, limiter.admit("a"));
        now.addAndGet(WarningLimiter.PERIOD_MILLIS - 1);
        assertEquals(-1, limiter.admit("a"));
        now.addAndGet(1);
        assertEquals(2, limiter.admit("a"));
        assertEquals(-1, limiter.admit("a"));
    }

    @Test
    void eachKeyHasItsOwnPeriod() {
        assertEquals(0, limiter.admit("a"));
        assertEquals(0, limiter.admit("b"));
        assertEquals(0, limiter.admit(null));
        assertEquals(-1, limiter.admit("b"));
    }
}
