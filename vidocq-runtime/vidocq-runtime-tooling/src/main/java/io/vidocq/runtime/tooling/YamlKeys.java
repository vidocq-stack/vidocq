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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * The keys of a YAML configuration file, read as {@code .properties} keys (Vidocq/vidocq#1402).
 *
 * <p>This is not a YAML parser: it reads the mappings of the file by their indentation, which is all a
 * configuration file of Spring Boot or Quarkus uses, and says what it did not read.</p>
 */
final class YamlKeys {

    /** A leaf of the file: its dotted path, as a {@code .properties} key, and the line it is written on. */
    record Key(int line, String path) {}

    /** A line, or the start of a part, that the reader did not read, and why. */
    record Problem(int line, String reason) {}

    /**
     * What a file holds.
     *
     * @param keys          the leaves, in the order of the file
     * @param problems      what was not read
     * @param documentLines the line of each {@code ---} that starts a document after the first, in order
     */
    record Result(List<Key> keys, List<Problem> problems, List<Integer> documentLines) {}

    /** What the reader says when it does not read something: its words end up in the report. */
    private static final String CANNOT = "cannot be read: ";

    /** A key whose value is not on its line yet: a leaf when nothing nested follows, a parent when something does. */
    private record Pending(int indent, String path, int line) {}

    /** A key that has children, and the indentation of the line it is written on. */
    private record Parent(int indent, String path) {}

    /** A key line cut in two: the key as written, whether it was quoted, and what follows the colon. */
    private record Entry(String key, boolean quoted, String rest) {}

    private final List<Key> keys = new ArrayList<>();
    private final List<Problem> problems = new ArrayList<>();
    private final List<Integer> documentLines = new ArrayList<>();
    private final Deque<Parent> parents = new ArrayDeque<>();
    private Pending pending;
    /** Lines indented deeper than this belong to the line before (a value on several lines, a block scalar). */
    private int skipIndent = -1;
    private int lastKeyIndent;
    private int reportedListIndent = -1;
    private boolean started;

    private YamlKeys() {}

    /**
     * Reads the keys of a YAML file's text. Never throws: what it cannot read is a {@link Problem}.
     *
     * @param text the file, with {@code \n} or {@code \r\n} line ends
     */
    static Result read(String text) {
        YamlKeys reader = new YamlKeys();
        String[] lines = text.split("\r?\n", -1);
        if (lines.length > 0 && !lines[0].isEmpty() && lines[0].charAt(0) == PropertyKeys.BYTE_ORDER_MARK) {
            lines[0] = lines[0].substring(1);
        }
        for (int i = 0; i < lines.length; i++) {
            reader.line(lines[i], i + 1);
        }
        reader.flushPending();
        return new Result(List.copyOf(reader.keys), List.copyOf(reader.problems), List.copyOf(reader.documentLines));
    }

    private void line(String raw, int number) {
        int indent = 0;
        while (indent < raw.length() && isBlank(raw.charAt(indent))) {
            indent++;
        }
        if (indent == raw.length() || raw.charAt(indent) == '#') {
            return;
        }
        if (skipIndent >= 0) {
            if (indent > skipIndent) {
                return;
            }
            skipIndent = -1;
        }
        String content = raw.substring(indent);
        if (indent == 0 && marker(content, number)) {
            return;
        }
        started = true;
        if (raw.substring(0, indent).indexOf('\t') >= 0) {
            problems.add(new Problem(number, CANNOT + "tab in the indentation"));
            pending = null;
            skipIndent = Math.max(lastKeyIndent, 0);
        } else if (content.equals("-") || content.startsWith("- ")) {
            listItem(content, indent, number);
        } else {
            keyLine(content, indent, number);
        }
    }

    /**
     * Handles the lines that are no mapping entry at the start of a line: {@code ---} starts a document, {@code ...}
     * ends one, and the directives. Says whether the line was one of them.
     */
    private boolean marker(String content, int number) {
        boolean start = isMarker(content, "---");
        if (!start && !isMarker(content, "...") && !content.startsWith("%YAML") && !content.startsWith("%TAG")) {
            return false;
        }
        flushPending();
        parents.clear();
        if (start) {
            if (started) {
                documentLines.add(number);
            }
            started = false;
        }
        return true;
    }

    private static boolean isMarker(String content, String marker) {
        return content.startsWith(marker) && (content.length() == 3 || isBlank(content.charAt(3)));
    }

    private void listItem(String content, int indent, int number) {
        String item = content.substring(1).strip();
        boolean mapping = !item.isEmpty() && item.charAt(0) != '[' && item.charAt(0) != '{'
                && parseEntry(item) != null;
        if (mapping) {
            // What the key holds is not read, so the key is not reported either.
            pending = null;
            if (reportedListIndent != indent) {
                problems.add(new Problem(number, "not read: list of mappings"));
                reportedListIndent = indent;
            }
        } else {
            // A list of scalars is the value of the key above it: a leaf, whose items are not read.
            flushPending();
        }
        skipIndent = indent;
    }

    private void keyLine(String content, int indent, int number) {
        reportedListIndent = -1;
        Entry entry = parseEntry(content);
        if (entry == null) {
            problems.add(new Problem(number, CANNOT + "not a mapping entry"));
            pending = null;
            skipIndent = indent;
            return;
        }
        if (pending != null) {
            if (indent > pending.indent()) {
                parents.push(new Parent(pending.indent(), pending.path()));
                pending = null;
            } else {
                flushPending();
            }
        }
        while (!parents.isEmpty() && parents.peek().indent() >= indent) {
            parents.pop();
        }
        lastKeyIndent = indent;
        if (!entry.quoted() && entry.key().equals("<<")) {
            problems.add(new Problem(number, CANNOT + "merge key"));
            skipIndent = indent;
            return;
        }
        String path = path(entry);
        value(entry.rest(), path, indent, number);
    }

    /** The path of a key: below a key, a quoted name stays quoted; at the top, it is a key written dotted. */
    private String path(Entry entry) {
        String parent = parents.isEmpty() ? "" : parents.peek().path();
        String segment = entry.quoted() && !parent.isEmpty() ? '"' + entry.key() + '"' : entry.key();
        return parent.isEmpty() ? segment : parent + '.' + segment;
    }

    private void value(String rest, String path, int indent, int number) {
        String value = stripTagAndComment(rest);
        if (value.startsWith("&")) {
            problems.add(new Problem(number, CANNOT + "anchor"));
            int space = value.indexOf(' ');
            value = space < 0 ? "" : stripTagAndComment(value.substring(space + 1));
        }
        if (value.isEmpty()) {
            pending = new Pending(indent, path, number);
            return;
        }
        skipIndent = indent;
        switch (value.charAt(0)) {
            case '*' -> {
                problems.add(new Problem(number, CANNOT + "alias"));
                keys.add(new Key(number, path));
            }
            case '{' -> problems.add(new Problem(number, CANNOT + "flow mapping"));
            case '[' -> {
                if (value.indexOf('{') >= 0) {
                    problems.add(new Problem(number, CANNOT + "flow sequence of mappings"));
                } else {
                    keys.add(new Key(number, path));
                }
            }
            default -> keys.add(new Key(number, path));
        }
    }

    private void flushPending() {
        if (pending != null) {
            keys.add(new Key(pending.line(), pending.path()));
            pending = null;
        }
    }

    /** The value without its comment, and without a {@code !tag} in front. */
    private static String stripTagAndComment(String rest) {
        String value = rest.strip();
        if (value.startsWith("!")) {
            int space = value.indexOf(' ');
            value = space < 0 ? "" : value.substring(space + 1).strip();
        }
        if (value.isEmpty() || value.charAt(0) == '#') {
            return "";
        }
        if (value.charAt(0) == '"' || value.charAt(0) == '\'') {
            int close = closingQuote(value, 0);
            return close < 0 ? value : value.substring(0, close + 1);
        }
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) == '#' && (value.charAt(i - 1) == ' ' || value.charAt(i - 1) == '\t')) {
                return value.substring(0, i).strip();
            }
        }
        return value;
    }

    /** The index of the quote that closes the one at {@code open}, or -1. */
    private static int closingQuote(String text, int open) {
        char quote = text.charAt(open);
        int i = open + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (quote == '"' && c == '\\') {
                i += 2;
            } else if (c != quote) {
                i++;
            } else if (quote == '\'' && i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                i += 2;
            } else {
                return i;
            }
        }
        return -1;
    }

    /** The key a line starts with and what follows its colon, or {@code null} when the line is no mapping entry. */
    private static Entry parseEntry(String content) {
        char first = content.charAt(0);
        if (first == '"' || first == '\'') {
            return quotedEntry(content);
        }
        if (first == '[' || first == '{' || (first == '?' && content.length() > 1 && content.charAt(1) == ' ')) {
            return null;
        }
        return plainEntry(content);
    }

    private static Entry quotedEntry(String content) {
        int close = closingQuote(content, 0);
        if (close < 0) {
            return null;
        }
        String after = content.substring(close + 1).stripLeading();
        if (after.isEmpty() || after.charAt(0) != ':' || (after.length() > 1 && !isBlank(after.charAt(1)))) {
            return null;
        }
        String key = content.substring(1, close);
        key = content.charAt(0) == '"' ? key.replace("\\\"", "\"") : key.replace("''", "'");
        return new Entry(key, true, after.substring(1));
    }

    private static Entry plainEntry(String content) {
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '#' && i > 0 && isBlank(content.charAt(i - 1))) {
                return null;
            }
            if (c == ':' && (i + 1 == content.length() || isBlank(content.charAt(i + 1)))) {
                String key = content.substring(0, i).strip();
                return key.isEmpty() ? null : new Entry(key, false, content.substring(i + 1));
            }
        }
        return null;
    }

    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t';
    }
}
