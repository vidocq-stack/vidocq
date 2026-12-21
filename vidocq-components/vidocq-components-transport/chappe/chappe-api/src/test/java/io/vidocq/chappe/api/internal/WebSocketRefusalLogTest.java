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
package io.vidocq.chappe.api.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/** The log of a refused WebSocket handshake: the origin and the path escaped and cut, the WARNING lines rationed. */
class WebSocketRefusalLogTest {

    private final AtomicLong now = new AtomicLong(1_000L);
    private final RecordingLogger log = new RecordingLogger();
    private final WebSocketRefusalLog refusals = new WebSocketRefusalLog(now::get);

    @Test
    void theLineEscapesAndCutsTheOriginAndThePath() {
        refusals.write(log, "http://a\r\né.example" + "x".repeat(10_000), "/p\n" + "y".repeat(10_000), "the setting");

        String line = log.at(System.Logger.Level.WARNING).getFirst().message();
        assertTrue(line.length() < 1_000, "length " + line.length());
        assertTrue(line.contains("http://a\\r\\n\\xe9.example"), line);
        assertTrue(line.contains("/p\\n"), line);
        assertTrue(line.contains("..."), line);
        assertTrue(line.endsWith("not allowed by the setting"), line);
        assertFalse(line.contains("\n"), line);
    }

    @Test
    void theDetailOfThePolicyFollowsTheSetting() {
        refusals.write(log, "http://a", "/ws", "the setting", ". Because");

        String line = log.at(System.Logger.Level.WARNING).getFirst().message();
        assertTrue(line.endsWith("not allowed by the setting. Because"), line);
    }

    @Test
    void aMissingOriginIsNamedNull() {
        refusals.write(log, null, "/ws", "the setting");

        assertTrue(log.at(System.Logger.Level.WARNING).getFirst().message().contains("origin null"));
    }

    @Test
    void refusalsPastTheBurstGoToDebugOnlyAndTheNextWarningCountsThem() {
        int total = WebSocketRefusalLog.BURST + 25;
        for (int i = 0; i < total; i++) refusals.write(log, "http://o" + i, "/ws", "s");

        assertEquals(
                WebSocketRefusalLog.BURST, log.at(System.Logger.Level.WARNING).size());
        assertEquals(total, log.at(System.Logger.Level.DEBUG).size(), "every refusal at DEBUG");

        now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        refusals.write(log, "http://later", "/ws", "s");

        var warnings = log.at(System.Logger.Level.WARNING);
        assertEquals(WebSocketRefusalLog.BURST + 1, warnings.size());
        assertTrue(warnings.getLast().message().contains("25 more refusals logged at DEBUG only"));
        assertFalse(warnings.getFirst().message().contains("more refusals"));
    }
}
