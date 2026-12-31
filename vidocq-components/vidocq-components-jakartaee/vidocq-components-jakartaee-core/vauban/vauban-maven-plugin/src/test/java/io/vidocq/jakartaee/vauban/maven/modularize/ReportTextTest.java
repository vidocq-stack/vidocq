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
package io.vidocq.jakartaee.vauban.maven.modularize;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportTextTest {

    @Test
    void plainTextIsLeftAsIs() {
        String plain = "com.acme.Foo$Bar — acme-1.0.jar (not in the closure) é";
        assertSame(plain, ReportText.escape(plain));
    }

    @Test
    void lineBreaksAndTerminalControlsAreWrittenAsEscapes() {
        assertEquals("a\\u000akept automatic: x\\u000d\\u001b[31m\\u0000\\u0009",
                ReportText.escape("a\nkept automatic: x\r\u001b[31m\u0000\t"));
        assertEquals("\\u007f\\u0085\\u009b\\u2028\\u2029", ReportText.escape("\u007f\u0085\u009b\u2028\u2029"));
    }

    @Test
    void aBackslashIsDoubledSoAnEscapeCannotBeForged() {
        assertEquals("a\\\\u000ab", ReportText.escape("a\\u000ab"));
    }

    @Test
    void nullReadsAsConcatenationWritesIt() {
        assertEquals("null", ReportText.escape(null));
    }

    @Test
    void binaryNamesAreDotSeparatedJavaIdentifiers() {
        assertTrue(ReportText.isBinaryName("com.acme.Foo"));
        assertTrue(ReportText.isBinaryName("com.acme.Foo$Bar"));
        assertTrue(ReportText.isBinaryName("Top"));
        assertTrue(ReportText.isBinaryName("été.Ça"));
        assertFalse(ReportText.isBinaryName(""));
        assertFalse(ReportText.isBinaryName("com..Foo"));
        assertFalse(ReportText.isBinaryName("com.acme."));
        assertFalse(ReportText.isBinaryName("com.1acme.Foo"));
        assertFalse(ReportText.isBinaryName("Svc\nkept automatic: x"));
        assertFalse(ReportText.isBinaryName("Svc kept"));
        assertFalse(ReportText.isBinaryName("Svc\u2028x"));
    }

    @Test
    void controlsJavaWouldIgnoreInAnIdentifierAreNotPartOfABinaryName() {
        // Character.isJavaIdentifierPart accepts ESC, DEL, the C1 controls and the format characters.
        assertFalse(ReportText.isBinaryName("Svc\u001b"));
        assertFalse(ReportText.isBinaryName("Svc\u007f"));
        assertFalse(ReportText.isBinaryName("Svc\u009b"));
        assertFalse(ReportText.isBinaryName("Svc\u202e"));
    }
}
