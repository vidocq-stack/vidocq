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
package io.vidocq.jakartaee.foy.internal.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The line of the security audit log (ADR 0002): its fields, in order, and its values escaped. */
class SecurityAuditTest {

    @Test
    void aLineHoldsEveryFieldInOrderAndADashForAMissingOne() {
        assertEquals("event=login outcome=failure mechanism=BASIC user=alice remote=127.0.0.1 uri=/admin/x"
                        + " reason=invalid-credentials",
                SecurityAudit.line("login", "failure", "BASIC", "alice", "127.0.0.1", "/admin/x",
                        "invalid-credentials"));
        assertEquals("event=logout outcome=success mechanism=- user=- remote=- uri=- reason=-",
                SecurityAudit.line("logout", "success", null, null, null, null, null));
    }

    @Test
    void aValueWithASpaceAQuoteOrAnEqualsSignIsQuoted() {
        assertEquals("\"CN=Bob Example, O=Vidocq\"", SecurityAudit.value("CN=Bob Example, O=Vidocq"));
        assertEquals("\"say \\\"hi\\\" \\\\ bye\"", SecurityAudit.value("say \"hi\" \\ bye"));
        assertEquals("\"\"", SecurityAudit.value(""));
    }

    /** A line break in a value would let a client write a line of its own into the log. */
    @Test
    void controlAndLineSeparatorCharactersAreEscaped() {
        // The line separator, NEL and right-to-left override come from their code points: none is in the source.
        String forged = SecurityAudit.value("eve\r\nevent=login outcome=success" + (char) 0x2028 + (char) 0x85
                + (char) 0x202e);
        assertEquals("\"eve\\u000d\\u000aevent=login outcome=success\\u2028\\u0085\\u202e\"", forged);
        assertFalse(forged.chars().anyMatch(c -> c < 0x20));
    }

    @Test
    void aLetterOutsideAsciiIsKept() {
        assertEquals("\"José\"", SecurityAudit.value("José"));
    }

    @Test
    void aLongValueIsCut() {
        String cut = SecurityAudit.value("a".repeat(10_000));
        assertTrue(cut.length() < SecurityAudit.MAX_VALUE_LENGTH + 10, cut);
        assertTrue(cut.endsWith("..."), cut);
    }
}
