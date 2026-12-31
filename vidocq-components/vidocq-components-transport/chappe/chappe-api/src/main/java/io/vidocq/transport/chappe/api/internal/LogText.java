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

/**
 * Text of a request made safe for a log line: what the client chose can neither break the line nor reach the terminal
 * of whoever reads the log as a control sequence (BUG-20261210-33, BUG-20261213-01). Not an API: the router of
 * {@code io.vidocq.transport.chappe.api} and the connections of {@code io.vidocq.transport.chappe.http} share it.
 */
public final class LogText {

    private LogText() {}

    /**
     * {@code text} with each character outside printable ASCII escaped ({@code \r}, {@code \n}, {@code \t},
     * {@code \xHH}, {@code \}{@code uHHHH}, a backslash doubled), cut after {@code max} characters with {@code ...}
     * appended; {@code "null"} for {@code null}.
     */
    public static String escaped(String text, int max) {
        if (text == null) return "null";
        var line = new StringBuilder(Math.min(text.length(), max) + 8);
        appendEscaped(line, text, max);
        return line.toString();
    }

    /** Appends {@code text} to {@code line} as {@link #escaped} gives it. */
    public static void appendEscaped(StringBuilder line, String text, int max) {
        int end = Math.min(text.length(), max);
        for (int i = 0; i < end; i++) {
            appendEscaped(line, text.charAt(i));
        }
        if (end < text.length()) line.append("...");
    }

    private static void appendEscaped(StringBuilder line, char c) {
        switch (c) {
            case '\r' -> line.append("\\r");
            case '\n' -> line.append("\\n");
            case '\t' -> line.append("\\t");
            case '\\' -> line.append("\\\\");
            default -> {
                if (c >= 0x20 && c < 0x7F) line.append(c);
                else if (c <= 0xFF) line.append("\\x").append(hex(c, 2));
                else line.append("\\u").append(hex(c, 4));
            }
        }
    }

    /** {@code c} as {@code digits} lowercase hex digits. */
    private static String hex(char c, int digits) {
        String hex = Integer.toHexString(c);
        return "0".repeat(digits - hex.length()) + hex;
    }
}
