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
package io.vidocq.jakartaee.foy.internal.error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;

class LoggedFailureTest {

    private static String trace(Throwable t) {
        var out = new StringWriter();
        t.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    @Test
    void theMessageOfEveryThrowableOfTheChainIsEscapedInTheTrace() {
        var cause = new NumberFormatException("For input string: \"1\r\n[INFO ] forged\"");
        var thrown = new IllegalStateException("outer\u001b[2J", cause);
        thrown.addSuppressed(new IllegalArgumentException("suppressed\nline"));

        String trace = trace(LoggedFailure.of(thrown));

        assertFalse(trace.contains("\u001b"), trace);
        assertFalse(trace.contains("\r"), trace);
        assertTrue(trace.lines().noneMatch(l -> l.startsWith("[INFO")), trace);
        assertFalse(trace.contains("suppressed\nline"), trace);
        assertEquals(1, trace.lines().filter(l -> l.startsWith("java.lang.IllegalStateException: ")).count(), trace);
        assertEquals(1, trace.lines().filter(l -> l.startsWith("Caused by: java.lang.NumberFormatException: "))
                .count(), trace);
        assertTrue(trace.contains("outer\\u001b[2J"), trace);
        assertTrue(trace.contains("1\\u000d\\u000a[INFO ] forged"), trace);
    }

    @Test
    void theStackOfTheOriginalIsKept() {
        var thrown = new IllegalStateException("x");

        assertEquals(java.util.List.of(thrown.getStackTrace()),
                java.util.List.of(LoggedFailure.of(thrown).getStackTrace()));
    }

    @Test
    void aCycleOfCausesEnds() {
        var a = new RuntimeException("a");
        var b = new RuntimeException("b", a);
        a.initCause(b);

        assertFalse(trace(LoggedFailure.of(a)).isEmpty());
    }

    @Test
    void nullStaysNull() {
        assertNull(LoggedFailure.of(null));
    }
}
