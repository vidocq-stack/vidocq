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
package io.vidocq.jakartaee.foy.internal.bridge;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class FoyResponseTest {

    /** #687: the supplier is the application's code: no monitor of the container is held while it runs. */
    @Test
    void theTrailerSupplierRunsOutsideTheMonitorOfTheResponse() {
        var response = new AtomicReference<FoyResponse>();
        var underMonitor = new AtomicBoolean();
        response.set(new FoyResponse(null, null, null, () -> {
            underMonitor.set(Thread.holdsLock(response.get()));
            return Map.of("x-checksum", "abc");
        }));
        assertEquals("abc", response.get().trailers().first("x-checksum").orElseThrow());
        assertFalse(underMonitor.get());
    }

    @Test
    void theTrailerSupplierRunsOnce() {
        var calls = new AtomicInteger();
        var response = new FoyResponse(null, null, null, () -> Map.of("x-call", "" + calls.incrementAndGet()));
        assertSame(response.trailers(), response.trailers());
        assertEquals(1, calls.get());
    }
}
