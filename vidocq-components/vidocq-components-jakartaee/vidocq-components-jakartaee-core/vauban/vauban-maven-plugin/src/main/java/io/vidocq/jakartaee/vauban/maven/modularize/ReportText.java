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

import io.vidocq.jakartaee.vauban.maven.module.JavaNames;

/**
 * Text read off a dependency jar, made safe for one line of the build log or of {@code report.txt}.
 *
 * <p>A jar decides its class names, its entry names and the lines of its service files. A class
 * constant pool accepts a line break or an escape sequence in a class name, and a zip entry name
 * accepts anything, so a jar could otherwise write lines of its own into the log and the report
 * ({@code vidocq:jlink} reads the {@code kept automatic: } lines back) or drive the terminal that
 * shows them. Every such value goes through {@link #escape} before it is logged or reported.
 */
public final class ReportText {

    private static final char LINE_SEPARATOR = 0x2028;
    private static final char PARAGRAPH_SEPARATOR = 0x2029;

    private ReportText() {}

    /**
     * {@code value} with every character that could end a line or drive a terminal written as
     * a backslash, {@code u} and four hexadecimal digits: the C0 controls, DEL, the C1 controls and the Unicode line and paragraph
     * separators. A backslash is doubled, so an escape in the output always comes from here.
     * {@code null} gives {@code "null"}, as string concatenation does.
     */
    public static String escape(Object value) {
        String s = String.valueOf(value);
        StringBuilder out = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            String replacement = replacementOf(c);
            if (replacement != null && out == null) {
                out = new StringBuilder(s.length() + 16).append(s, 0, i);
            }
            if (out != null) {
                if (replacement != null) {
                    out.append(replacement);
                } else {
                    out.append(c);
                }
            }
        }
        return out == null ? s : out.toString();
    }

    private static String replacementOf(char c) {
        if (c == '\\') {
            return "\\\\";
        }
        if (c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR) {
            return String.format("\\u%04x", (int) c);
        }
        return null;
    }

    /** A type's binary name, as {@link JavaNames#isQualifiedName} defines it. */
    static boolean isBinaryName(String name) {
        return JavaNames.isQualifiedName(name);
    }
}
