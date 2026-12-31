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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * The log of a takeover no protocol of the transport runs: the type and the path escaped and cut, the WARNING lines
 * rationed, as any line a client can make the server write by repeating a request.
 */
class TakeoverRefusalLogTest {

    private final AtomicLong now = new AtomicLong(1_000L);
    private final RecordingLogger log = new RecordingLogger();
    private final TakeoverRefusalLog refusals = new TakeoverRefusalLog(now::get);

    @Test
    void theLineNamesTheTypeAndEscapesAndCutsThePath() {
        refusals.write(log, TakeoverRefusalLogTest.class, "/p\r\n" + "y".repeat(10_000));

        String line = log.at(System.Logger.Level.WARNING).getFirst().message();
        assertTrue(line.length() < 1_000, "length " + line.length());
        assertTrue(line.contains(TakeoverRefusalLogTest.class.getName()), line);
        assertTrue(line.contains("/p\\r\\n"), line);
        assertTrue(line.contains("..."), line);
        assertTrue(line.endsWith("answered 500"), line);
    }

    @Test
    void theWarningLinesAreRationed() {
        for (int i = 0; i < TakeoverRefusalLog.BURST + 5; i++) {
            refusals.write(log, TakeoverRefusalLogTest.class, "/p");
        }

        assertEquals(
                TakeoverRefusalLog.BURST, log.at(System.Logger.Level.WARNING).size());
        assertEquals(
                TakeoverRefusalLog.BURST + 5, log.at(System.Logger.Level.DEBUG).size());
    }
}
