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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/** The log of a handler that failed: one escaped, bounded line, the stack trace at DEBUG, the WARNING lines rationed. */
class HandlerFailureLogTest {

    private record Entry(System.Logger.Level level, String message, Throwable thrown) {}

    /** A logger that records every call, every level enabled. */
    private static final class Recording implements System.Logger {
        final List<Entry> entries = new ArrayList<>();

        @Override
        public String getName() {
            return "test";
        }

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            entries.add(new Entry(level, msg, thrown));
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            entries.add(new Entry(level, format, null));
        }

        List<Entry> at(Level level) {
            return entries.stream().filter(e -> e.level() == level).toList();
        }
    }

    private final AtomicLong now = new AtomicLong(1_000L);
    private final Recording log = new Recording();
    private final HandlerFailureLog failures = new HandlerFailureLog(now::get);

    @Test
    void theLineEscapesThePathAndTheFailureMessage() {
        var failure = new IllegalStateException("bad\r\nX-Forged: 1" + (char) 0x9b);

        failures.write(log, "GET", "/a\r\n" + (char) 0x9b + "\\" + (char) 0xe9 + (char) 0x2028, failure);

        var warning = log.at(System.Logger.Level.WARNING).getFirst();
        assertEquals(
                "The handler of GET /a\\r\\n\\x9b\\\\\\xe9\\u2028 failed"
                        + " (java.lang.IllegalStateException: bad\\r\\nX-Forged: 1\\x9b), answered 500",
                warning.message());
        assertNull(warning.thrown(), "no stack trace at WARNING");
        var debug = log.at(System.Logger.Level.DEBUG).getFirst();
        assertSame(failure, debug.thrown(), "the stack trace at DEBUG");
        assertEquals(warning.message(), debug.message());
    }

    @Test
    void theLineNamesTheHandlerAndWhatTheServerDidWithTheFailure() {
        var failure = new IllegalStateException("bad\r\nX-Forged: 1");

        failures.write(log, "upgrade handler", "GET", "/u\r\n", failure, "connection closed");

        var warning = log.at(System.Logger.Level.WARNING).getFirst();
        assertEquals(
                "The upgrade handler of GET /u\\r\\n failed"
                        + " (java.lang.IllegalStateException: bad\\r\\nX-Forged: 1), connection closed",
                warning.message());
        assertNull(warning.thrown(), "no stack trace at WARNING");
        assertSame(failure, log.at(System.Logger.Level.DEBUG).getFirst().thrown(), "the stack trace at DEBUG");
    }

    @Test
    void theFailuresOfEveryKindOfHandlerShareOneRation() {
        for (int i = 0; i < HandlerFailureLog.BURST; i++) failures.write(log, "GET", "/p", new IllegalStateException());
        failures.write(log, "WebSocket handler", "GET", "/ws", new IllegalStateException(), "reported to onError");

        assertEquals(
                HandlerFailureLog.BURST, log.at(System.Logger.Level.WARNING).size(), "WARNING lines rationed");
        assertEquals(
                HandlerFailureLog.BURST + 1, log.at(System.Logger.Level.DEBUG).size(), "every failure at DEBUG");
    }

    @Test
    void aFailureWithoutMessageIsNamedByItsClass() {
        failures.write(log, "GET", "/a", new IllegalStateException());

        assertEquals(
                "The handler of GET /a failed (java.lang.IllegalStateException), answered 500",
                log.at(System.Logger.Level.WARNING).getFirst().message());
    }

    @Test
    void theLineCutsALongMessage() {
        failures.write(log, "GET", "/a", new IllegalStateException("\n".repeat(10_000)));

        String line = log.at(System.Logger.Level.WARNING).getFirst().message();
        assertTrue(line.length() < 1_000, "length " + line.length());
        assertTrue(line.endsWith("...), answered 500"), line);
        assertFalse(line.contains("\n"), line);
    }

    @Test
    void theLineCutsALongPath() {
        failures.write(log, "GET", "/" + "é".repeat(10_000), new IllegalStateException());

        String line = log.at(System.Logger.Level.WARNING).getFirst().message();
        assertTrue(line.length() < 2_000, "length " + line.length());
        assertTrue(line.contains("... failed"), line);
    }

    @Test
    void failuresPastTheBurstGoToDebugOnlyAndTheNextWarningCountsThem() {
        int total = HandlerFailureLog.BURST + 25;
        for (int i = 0; i < total; i++) failures.write(log, "GET", "/p" + i, new IllegalStateException());

        assertEquals(
                HandlerFailureLog.BURST, log.at(System.Logger.Level.WARNING).size(), "WARNING lines rationed");
        assertEquals(total, log.at(System.Logger.Level.DEBUG).size(), "every failure at DEBUG");

        now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        failures.write(log, "GET", "/later", new IllegalStateException());

        var warnings = log.at(System.Logger.Level.WARNING);
        assertEquals(HandlerFailureLog.BURST + 1, warnings.size());
        String last = warnings.getLast().message();
        assertTrue(last.contains("/later"), last);
        assertTrue(last.contains("25 more handler failures logged at DEBUG only"), last);
        assertFalse(warnings.getFirst().message().contains("more handler failures"));
    }

    @Test
    void theAllowanceRefillsWithTimeUpToTheBurst() {
        for (int i = 0; i < HandlerFailureLog.BURST; i++) failures.write(log, "GET", "/p", new IllegalStateException());
        now.addAndGet(TimeUnit.HOURS.toNanos(1));
        for (int i = 0; i < 3 * HandlerFailureLog.BURST; i++) {
            failures.write(log, "GET", "/q", new IllegalStateException());
        }

        assertEquals(
                2 * HandlerFailureLog.BURST, log.at(System.Logger.Level.WARNING).size());
    }

    @Test
    void escapedKeepsPrintableAsciiAndCuts() {
        assertEquals("abc", LogText.escaped("abc", 10));
        assertEquals("ab...", LogText.escaped("abcdef", 2));
        assertEquals("\\t\\x00\\x7f", LogText.escaped("\t\u0000\u007f", 10));
        assertEquals("null", LogText.escaped(null, 10));
    }
}
