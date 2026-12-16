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
package io.vidocq.runtime.spi.report;

/**
 * The characters a text written on one line of a log or of a line-based file must not hold: they break the line,
 * forge a record, or show the reader something other than what is written. The startup report, the dev console and
 * the dev reload loop all decide with {@link #unsafe(int)}, so that what one of them writes the others read the same.
 */
public final class LineText {

    private LineText() {}

    /**
     * Whether {@code codePoint} could break a line or mislead its reader: a control character (C0 and C1, among them
     * {@code CR}, {@code LF}, {@code ESC} and {@code NEL}), an invisible formatting character (a bidirectional
     * override, a zero-width space), or the Unicode line or paragraph separator.
     *
     * @param codePoint a Unicode code point
     * @return {@code true} when the code point must not reach a line as it is
     */
    public static boolean unsafe(int codePoint) {
        int type = Character.getType(codePoint);
        return Character.isISOControl(codePoint) || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR;
    }

    /**
     * Whether {@code text} holds no {@linkplain #unsafe(int) unsafe} character.
     *
     * @param text the text
     * @return {@code true} when the text can be written on one line as it is
     */
    public static boolean safe(CharSequence text) {
        return text.codePoints().noneMatch(LineText::unsafe);
    }

    /**
     * {@code text} with each {@linkplain #unsafe(int) unsafe} character replaced by {@code ?}.
     *
     * @param text the text
     * @return the text, safe to write on one line
     */
    public static String replaceUnsafe(String text) {
        if (safe(text)) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().forEach(codePoint -> {
            if (unsafe(codePoint)) {
                out.append('?');
            } else {
                out.appendCodePoint(codePoint);
            }
        });
        return out.toString();
    }
}
