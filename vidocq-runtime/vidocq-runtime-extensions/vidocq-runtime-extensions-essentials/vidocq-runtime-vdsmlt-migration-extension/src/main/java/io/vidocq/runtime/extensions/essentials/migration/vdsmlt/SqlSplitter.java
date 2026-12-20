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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits the text of a script into statements, at each {@code ;} outside of a string, an identifier, a comment and
 * a dollar-quoted body, in one pass.
 *
 * <p>Recognised: single-quoted strings ({@code ''} is a quote; {@code E'...'} also takes a backslash escape),
 * double-quoted and backtick-quoted identifiers, {@code --} comments, nested {@code /* ... *}{@code /} comments, and
 * {@code $$...$$} or {@code $tag$...$tag$} bodies. Not recognised: the client-side delimiters of procedural blocks
 * (Oracle {@code /}, SQL Server {@code GO}, MySQL {@code DELIMITER}).
 */
final class SqlSplitter {

    private SqlSplitter() {}

    /**
     * The statements of {@code script}, in order, each trimmed, its comments kept. A last statement without
     * {@code ;} counts; a blank statement and one made of comments only are dropped.
     *
     * @throws IllegalArgumentException for an unterminated string, quoted identifier, block comment or dollar quote,
     *                                  naming it and the line where it opened: the rest of the script would
     *                                  otherwise be taken for its text, and silently never run
     */
    static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        int length = script.length();
        int start = 0;
        int i = 0;
        boolean content = false;
        while (i < length) {
            char c = script.charAt(i);
            if (c == ';') {
                add(statements, script, start, i, content);
                i++;
                start = i;
                content = false;
            } else if (c == '\'') {
                i = quoted(script, i, '\'', escapeString(script, i), "string");
                content = true;
            } else if (c == '"' || c == '`') {
                i = quoted(script, i, c, false, "quoted identifier");
                content = true;
            } else if (c == '-' && next(script, i) == '-') {
                i = lineComment(script, i);
            } else if (c == '/' && next(script, i) == '*') {
                i = blockComment(script, i);
            } else if (c == '$' && dollarTagEnd(script, i) >= 0) {
                i = dollarQuoted(script, i, dollarTagEnd(script, i));
                content = true;
            } else {
                content |= !Character.isWhitespace(c);
                i++;
            }
        }
        add(statements, script, start, length, content);
        return statements;
    }

    private static void add(List<String> statements, String script, int start, int end, boolean content) {
        if (content) {
            statements.add(script.substring(start, end).strip());
        }
    }

    private static char next(String script, int i) {
        return i + 1 < script.length() ? script.charAt(i + 1) : '\0';
    }

    /** Whether the quote at {@code i} opens an {@code E'...'} string, which a backslash escapes in. */
    private static boolean escapeString(String script, int i) {
        return i >= 1 && (script.charAt(i - 1) == 'E' || script.charAt(i - 1) == 'e')
                && (i < 2 || !identifierPart(script.charAt(i - 2)));
    }

    /** The index after the string or identifier that opens at {@code i}; a doubled quote is part of it. */
    private static int quoted(String script, int i, char quote, boolean backslashEscapes, String what) {
        int length = script.length();
        int j = i + 1;
        while (j < length) {
            char c = script.charAt(j);
            if (backslashEscapes && c == '\\') {
                j += 2;
            } else if (c == quote) {
                if (next(script, j) != quote) {
                    return j + 1;
                }
                j += 2;
            } else {
                j++;
            }
        }
        throw unterminated(script, i, what, "");
    }

    /** The index of the line end ({@code \n} or {@code \r}) that closes the comment opened at {@code i}. */
    private static int lineComment(String script, int i) {
        int j = i;
        while (j < script.length() && script.charAt(j) != '\n' && script.charAt(j) != '\r') {
            j++;
        }
        return j;
    }

    /** The index after the comment opened at {@code i}, which nests as PostgreSQL's does. */
    private static int blockComment(String script, int i) {
        int length = script.length();
        int depth = 1;
        int j = i + 2;
        while (j < length && depth > 0) {
            if (script.charAt(j) == '/' && next(script, j) == '*') {
                depth++;
                j += 2;
            } else if (script.charAt(j) == '*' && next(script, j) == '/') {
                depth--;
                j += 2;
            } else {
                j++;
            }
        }
        if (depth > 0) {
            throw unterminated(script, i, "block comment", ": a /* inside a comment opens a nested one, as in"
                    + " PostgreSQL, so each needs its own */ (a path such as src/*.sql does)");
        }
        return j;
    }

    /**
     * The index of the {@code $} that closes the tag opened at {@code i}, such as the second of {@code $$} or the
     * last of {@code $body$}, or {@code -1} when {@code $} at {@code i} opens no dollar quote: it ends an identifier
     * ({@code a$b$c}), or it starts a positional parameter ({@code $1}).
     */
    private static int dollarTagEnd(String script, int i) {
        if (i > 0 && identifierPart(script.charAt(i - 1))) {
            return -1;
        }
        int j = i + 1;
        while (j < script.length()) {
            char c = script.charAt(j);
            if (c == '$') {
                return j;
            }
            boolean first = j == i + 1;
            if (!(Character.isLetter(c) || c == '_' || (!first && Character.isDigit(c)))) {
                return -1;
            }
            j++;
        }
        return -1;
    }

    /** The index after the body that the tag {@code script[i..tagEnd]} opens and its twin closes. */
    private static int dollarQuoted(String script, int i, int tagEnd) {
        String tag = script.substring(i, tagEnd + 1);
        int close = script.indexOf(tag, tagEnd + 1);
        if (close < 0) {
            throw unterminated(script, i, "dollar-quoted body " + tag, "");
        }
        return close + tag.length();
    }

    private static IllegalArgumentException unterminated(String script, int opened, String what, String hint) {
        int line = 1;
        for (int k = 0; k < opened; k++) {
            char c = script.charAt(k);
            if (c == '\n' || (c == '\r' && next(script, k) != '\n')) {
                line++;
            }
        }
        return new IllegalArgumentException("unterminated " + what + " opened at line " + line + hint);
    }

    private static boolean identifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
