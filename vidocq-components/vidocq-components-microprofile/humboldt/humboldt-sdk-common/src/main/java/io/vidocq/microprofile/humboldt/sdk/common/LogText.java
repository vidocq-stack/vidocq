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

/**
 * Makes a text that the application or a remote peer chose fit for one log line: a span name, an attribute value,
 * a log record body, a metric description.
 *
 * <p>The text is escaped as in a Java string literal: a backslash is doubled, carriage return, line feed and tab are
 * written by their letter (<code>&#92;r</code>, <code>&#92;n</code>, <code>&#92;t</code>), the other control
 * characters and the Unicode line and paragraph separators by their code (<code>&#92;u001b</code>). Such a text
 * cannot start a line of its own, so it cannot pass for an entry of another component, and an escape it seems to
 * hold cannot be mistaken for one this class wrote. A text with none of these characters comes back unchanged.</p>
 */
public final class LogText {

    private static final char[] HEX = {'0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'};
    private static final char LINE_SEPARATOR = (char) 0x2028;
    private static final char PARAGRAPH_SEPARATOR = (char) 0x2029;

    private LogText() {
    }

    /**
     * @param text the text to log, {@code null} included
     * @return the text escaped; {@code text} itself when it has nothing to escape, {@code "null"} for {@code null}
     */
    public static String escape(String text) {
        if (text == null) return "null";
        int first = firstToEscape(text);
        if (first < 0) return text;
        StringBuilder out = new StringBuilder(text.length() + 16).append(text, 0, first);
        for (int i = first; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\r' -> out.append("\\r");
                case '\n' -> out.append("\\n");
                case '\t' -> out.append("\\t");
                default -> {
                    if (needsEscape(c)) {
                        out.append('\\').append('u').append(HEX[(c >> 12) & 0xF]).append(HEX[(c >> 8) & 0xF])
                                .append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static int firstToEscape(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (needsEscape(text.charAt(i))) return i;
        }
        return -1;
    }

    private static boolean needsEscape(char c) {
        return c == '\\' || Character.isISOControl(c) || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR;
    }
}
