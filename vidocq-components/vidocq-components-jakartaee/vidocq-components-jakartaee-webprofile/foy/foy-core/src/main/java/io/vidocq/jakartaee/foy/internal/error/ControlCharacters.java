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

/**
 * Escapes the control characters of a text bound for the server log: a request value (an HTTP/2 client can send CR
 * and LF in a field value) or an application message. Each C0 control, DEL, C1 control and the line and paragraph
 * separators (U+2028, U+2029) become a Java Unicode escape (a backslash, {@code u} and four hexadecimal digits:
 * CR is written {@code \}{@code u000d}), so one log record stays one line and keeps the value readable. A backslash
 * becomes two, so an escape sequence the text held literally stays apart from an escaped character. A text with no
 * backslash and none of these characters is returned as is.
 */
public final class ControlCharacters {

    private ControlCharacters() {
    }

    /** {@code text} with its control characters and backslashes escaped; {@code null} stays {@code null}. */
    public static String escape(String text) {
        if (text == null) return null;
        int first = 0;
        while (first < text.length() && replacement(text.charAt(first)) == null) first++;
        if (first == text.length()) return text;
        var out = new StringBuilder(text.length() + 16).append(text, 0, first);
        for (int i = first; i < text.length(); i++) {
            char c = text.charAt(i);
            String replacement = replacement(c);
            if (replacement == null) out.append(c);
            else out.append(replacement);
        }
        return out.toString();
    }

    /** What {@code c} is written as, or {@code null} when it is kept as is. */
    private static String replacement(char c) {
        if (c == '\\') return "\\\\";
        boolean control = c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == 0x2028 || c == 0x2029;
        return control ? String.format("\\u%04x", (int) c) : null;
    }
}
