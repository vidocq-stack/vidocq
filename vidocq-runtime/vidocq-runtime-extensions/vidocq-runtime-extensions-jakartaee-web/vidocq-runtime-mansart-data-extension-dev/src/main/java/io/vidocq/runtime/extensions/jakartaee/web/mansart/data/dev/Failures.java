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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.data.dev;

import io.vidocq.runtime.spi.SecretValues;

import java.util.regex.Pattern;

/**
 * What a failing method shows (spec §7): the class of its exception and its message, cut at {@value #MAX_MESSAGE}
 * characters, with any {@code user:password@} masked as {@code ***:***@} — a dev launch only, but a JDBC URL may
 * still carry a real password.
 */
final class Failures {

    /** The longest message shown. */
    static final int MAX_MESSAGE = 500;

    /** What replaces a user and its password. */
    private static final String CREDENTIALS_MASK = "***:***@";

    /** A line break with the blanks around it. */
    private static final Pattern LINE_BREAK = Pattern.compile("\\s*\\R\\s*");

    private Failures() {}

    /** {@code <exception class>: <message>}, masked then cut; the class alone when there is no message. */
    static String text(Throwable failure) {
        String name = failure.getClass().getName();
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return name;
        }
        return name + ": " + cut(mask(message), MAX_MESSAGE);
    }

    /**
     * {@code text} with each {@code user:password@} replaced by {@code ***:***@}, and the secrets
     * {@link SecretValues#maskText} finds, such as {@code ;PASSWORD=…} or {@code ?password=…}, by {@code ***}.
     * {@code maskText} also masks the user information of a URL whose password holds a {@code /},
     * {@code //app:a/b@}, which no segment holds whole, and Oracle's {@code jdbc:oracle:thin:user/password@}.
     *
     * <p>A user and a password lie in a segment with no blank and no {@code /}: the user is a run of characters other
     * than {@code :} and {@code @} followed by {@code :}, and the password runs to the last {@code @} of the segment,
     * so that one holding an {@code @} is masked whole. Each segment is read once: the time is linear in the length.
     */
    static String mask(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int start = 0;
        while (start < text.length()) {
            int end = start;
            while (end < text.length() && !endsSegment(text.charAt(end))) {
                end++;
            }
            appendSegment(text, start, end, out);
            if (end < text.length()) {
                out.append(text.charAt(end));
            }
            start = end + 1;
        }
        return SecretValues.maskText(out.toString());
    }

    private static boolean endsSegment(char c) {
        return c == '/' || Character.isWhitespace(c);
    }

    /** Appends the segment {@code [from, to)} of {@code text}, its {@code user:password@} masked when it has one. */
    private static void appendSegment(String text, int from, int to, StringBuilder out) {
        int lastAt = to - 1;
        while (lastAt >= from && text.charAt(lastAt) != '@') {
            lastAt--;
        }
        int user = lastAt >= from ? credentialsStart(text, from, lastAt) : -1;
        if (user < 0) {
            out.append(text, from, to);
        } else {
            out.append(text, from, user).append(CREDENTIALS_MASK).append(text, lastAt + 1, to);
        }
    }

    /**
     * Where the user of a {@code user:password@} starts before {@code lastAt}: the first non-empty run of characters
     * other than {@code :} and {@code @} that a {@code :} follows; {@code -1} when there is none.
     */
    private static int credentialsStart(String text, int from, int lastAt) {
        int runStart = from;
        for (int i = from; i < lastAt; i++) {
            char c = text.charAt(i);
            if (c == ':' && i > runStart) {
                return runStart;
            }
            if (c == ':' || c == '@') {
                runStart = i + 1;
            }
        }
        return -1;
    }

    /** {@code text} on one line, for a summary: each line break and the blanks around it become one space. */
    static String line(String text) {
        return LINE_BREAK.matcher(text).replaceAll(" ");
    }

    /** {@code text} cut after {@code max} characters with {@code …}, never inside a surrogate pair. */
    static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = max;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + "…";
    }
}
