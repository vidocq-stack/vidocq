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
package io.vidocq.runtime.tooling;

import java.util.ArrayList;
import java.util.List;

/**
 * The keys of a {@code .properties} file with the line each is written on (Vidocq/vidocq#1402). The values are not
 * read: the migration analysis matches keys.
 */
final class PropertyKeys {

    /** A key and the line its entry starts on. */
    record Key(int line, String key) {}

    /** The byte order mark some editors write at the start of a file. */
    static final char BYTE_ORDER_MARK = 0xFEFF;

    private PropertyKeys() {}

    /** The keys of the text, in order; a line continued with a backslash is one entry, at the line it starts on. */
    static List<Key> read(String text) {
        String[] lines = text.split("\r?\n", -1);
        if (lines.length > 0 && !lines[0].isEmpty() && lines[0].charAt(0) == BYTE_ORDER_MARK) {
            lines[0] = lines[0].substring(1);
        }
        List<Key> keys = new ArrayList<>();
        int next = 0;
        while (next < lines.length) {
            int start = next + 1;
            StringBuilder logical = new StringBuilder(lines[next++].stripLeading());
            while (endsWithContinuation(logical) && next < lines.length) {
                logical.setLength(logical.length() - 1);
                logical.append(lines[next++].stripLeading());
            }
            if (!logical.isEmpty() && logical.charAt(0) != '#' && logical.charAt(0) != '!') {
                keys.add(new Key(start, keyOf(logical)));
            }
        }
        return keys;
    }

    private static boolean endsWithContinuation(CharSequence line) {
        int backslashes = 0;
        for (int i = line.length() - 1; i >= 0 && line.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return backslashes % 2 == 1;
    }

    /** The key at the start of a logical line: up to the first unescaped {@code =}, {@code :} or blank. */
    private static String keyOf(CharSequence line) {
        StringBuilder key = new StringBuilder();
        int i = 0;
        while (i < line.length() && !isSeparator(line.charAt(i))) {
            char c = line.charAt(i++);
            if (c == '\\' && i < line.length()) {
                char escaped = line.charAt(i++);
                if (escaped == 'u' && isHex(line, i)) {
                    key.append((char) Integer.parseInt(line.subSequence(i, i + 4).toString(), 16));
                    i += 4;
                } else {
                    key.append(escaped);
                }
            } else {
                key.append(c);
            }
        }
        return key.toString();
    }

    private static boolean isSeparator(char c) {
        return c == '=' || c == ':' || c == ' ' || c == '\t' || c == '\f';
    }

    private static boolean isHex(CharSequence text, int from) {
        if (from + 4 > text.length()) {
            return false;
        }
        for (int i = from; i < from + 4; i++) {
            if (Character.digit(text.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }
}
