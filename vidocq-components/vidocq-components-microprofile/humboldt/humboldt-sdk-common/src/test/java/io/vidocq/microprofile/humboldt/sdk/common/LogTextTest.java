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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class LogTextTest {

    @Test
    void an_ordinary_text_is_returned_as_it_is() {
        String text = "GET /orders/{id} élan {\"a\":1} 'quoted'";
        assertSame(text, LogText.escape(text));
    }

    @Test
    void line_breaks_and_tabs_are_written_by_their_letter() {
        assertEquals("a\\r\\nb\\tc\\nd", LogText.escape("a\r\nb\tc\nd"));
    }

    @Test
    void the_other_control_characters_and_the_unicode_line_separators_are_written_by_their_code() {
        String separators = String.valueOf((char) 0x2028) + (char) 0x2029;
        assertEquals("\\u001b[31m\\u0000\\u007f\\u0085\\u2028\\u2029",
                LogText.escape("\u001b[31m\u0000\u007f\u0085" + separators));
    }

    @Test
    void a_backslash_is_doubled_so_that_an_escape_cannot_be_forged() {
        assertEquals("C:\\\\temp \\\\n\\n", LogText.escape("C:\\temp \\n\n"));
    }

    @Test
    void null_reads_null() {
        assertEquals("null", LogText.escape(null));
    }
}
