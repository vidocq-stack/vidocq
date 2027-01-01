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

import java.util.ArrayList;

/**
 * The path of a request resolved once, before the router picks a route: a {@code .} segment is removed, a {@code ..}
 * segment removes the one before it (RFC 3986 §5.2.4), and an empty segment is folded, a trailing slash kept. A front
 * proxy that resolves dot segments before it applies its path rules, a route, a mount, a filter and a static file
 * handler then all see one spelling of the path: {@code /public/../admin}, {@code //admin} and {@code /./admin} are
 * {@code /admin} for all of them (BUG-20261219-43). The connection leaves the request target as it came: a Servlet or
 * a REST container behind a mount resolves it the way its own specification says.
 *
 * <p>Three kinds of paths cannot be resolved and are refused: a {@code ..} that would climb above the root; a dot
 * segment spelt in a way that a proxy or a file system may read as one while it is not a plain {@code .} or
 * {@code ..} between two {@code /}: its dots percent-encoded ({@code %2e}, RFC 3986 §6.2.2.2), with path parameters
 * ({@code ..;x}), or cut off by an encoded slash ({@code %2F}), an encoded backslash ({@code %5C}) or a backslash; and
 * a {@code ..} after an empty segment ({@code /a//../b}) or after a segment of path parameters alone
 * ({@code /a/;x/../b}), which a Servlet container empties before it resolves the path: containers then remove either
 * the empty segment or the one before it, so no single reading holds for all of them (Servlet 6.1 §3.5.2 counts it
 * among the suspicious sequences). A segment that holds dots among other characters ({@code ..a}, {@code ...}) is not
 * a dot segment. The query is kept as it came.
 */
public final class PathNormalization {

    private static final int ESCAPE = 3;

    /** What a segment between two {@code /} is. */
    private enum Segment {
        NAME,
        EMPTY,
        DOT,
        DOT_DOT,
        REFUSED
    }

    private PathNormalization() {}

    /**
     * {@code target} with its path resolved, the same instance when there was nothing to resolve; {@code null} when
     * it cannot be resolved within the root. A target that is not an origin-form ({@code *}, an authority, an
     * absolute-form) is returned as it is.
     */
    public static String normalize(String target) {
        if (target == null || target.isEmpty() || target.charAt(0) != '/') return target;
        int query = target.indexOf('?');
        int end = query < 0 ? target.length() : query;
        boolean resolves = false;
        boolean afterEmpty = false;
        int start = 1;
        while (start <= end) {
            int slash = segmentEnd(target, start, end);
            Segment segment = segment(target, start, slash);
            if (segment == Segment.REFUSED || (segment == Segment.DOT_DOT && afterEmpty)) return null;
            // A trailing empty segment is the trailing slash: kept, nothing to resolve.
            resolves |= segment != Segment.NAME && !(segment == Segment.EMPTY && slash == end);
            // A segment of path parameters alone is empty to a Servlet container; a . segment between changes nothing.
            if (segment != Segment.DOT) {
                afterEmpty = segment == Segment.EMPTY || (segment == Segment.NAME && target.charAt(start) == ';');
            }
            start = slash + 1;
        }
        return resolves ? resolve(target, end) : target;
    }

    /**
     * The path the router picks a route and a mount on, from a path {@link #normalize} resolved: the path parameters of
     * each segment removed ({@code /admin;x/a} is {@code /admin/a}, a segment of parameters alone folded), and the
     * percent-encoded unreserved characters decoded ({@code ALPHA DIGIT - . _ ~}, RFC 3986 §6.2.2.2:
     * {@code /%61dmin} is {@code /admin}), and so are those of the sub-delimiters a path holds and of {@code :} and
     * {@code @} ({@code ! $ & ' ( ) * + , = : @}: {@code /admin%40x} is {@code /admin@x}, as a Servlet container
     * reads it), but for {@code ;}, which a later decoding would take for a path parameter. A Servlet container
     * behind a mount reads the path that way, so it never resolves another resource than the one the router chose.
     * Any other escape is kept, its hexadecimal digits in upper case ({@code %c3%a9} is {@code %C3%A9}, RFC 3986
     * §6.2.2.1), so that one spelling of it is compared whatever the case it was sent in (BUG-20270101-112). The same
     * instance when {@code path} holds neither a {@code ;} nor a {@code %}.
     *
     * <p>The key is a fixed point: read again, it is the same key, and a capture decoded from it is decoded once.
     * {@code null} when it would not be, the path to be refused: a {@code %} that starts no escape followed, in the
     * key, by two hex digits decoded from escapes ({@code %%32e} would be {@code %2e}, an escape the path never held).
     */
    public static String routingKey(String path) {
        if (path.indexOf(';') < 0 && path.indexOf('%') < 0) return path;
        var key = new StringBuilder(path.length());
        int end = path.length();
        boolean trailingSlash = false;
        int start = 1;
        while (start <= end) {
            int slash = segmentEnd(path, start, end);
            int parameters = path.indexOf(';', start);
            int stop = parameters < 0 || parameters > slash ? slash : parameters;
            if (stop > start) {
                key.append('/');
                if (!appendNormalizingEscapes(key, path, start, stop)) return null;
            }
            trailingSlash = slash == end && stop == start;
            start = slash + 1;
        }
        if (key.isEmpty() || trailingSlash) key.append('/');
        return key.toString();
    }

    /**
     * Appends {@code path[start, stop)}, its escapes of an unreserved character or of a sub-delimiter (but {@code ;})
     * decoded, the others with their digits in upper case; {@code false} when a {@code %} that starts no escape is
     * followed in {@code key} by two hex digits, which would read as a new escape.
     */
    private static boolean appendNormalizingEscapes(StringBuilder key, String path, int start, int stop) {
        // Where the last % that starts no escape went in the key, or -1.
        int lonePercent = -1;
        int i = start;
        while (i < stop) {
            if (path.charAt(i) == '%' && !isEscape(path, i, stop)) lonePercent = key.length();
            i = appendNormalizingOne(key, path, i, stop);
            // Two characters after a lone %, the key shows whether they made an escape of it.
            if (lonePercent >= 0 && key.length() - lonePercent == ESCAPE) {
                if (isEscape(key, lonePercent, key.length())) return false;
                lonePercent = -1;
            }
        }
        return true;
    }

    /**
     * Appends the character at {@code i}, or the escape at {@code i}: decoded when it is that of an unreserved
     * character or of a sub-delimiter (but {@code ;}), else with its digits in upper case; returns the index after
     * what it read.
     */
    private static int appendNormalizingOne(StringBuilder key, String path, int i, int stop) {
        char c = path.charAt(i);
        if (c != '%' || !isEscape(path, i, stop)) {
            key.append(c);
            return i + 1;
        }
        int value = hex(path.charAt(i + 1)) * 16 + hex(path.charAt(i + 2));
        if (decodesInAKey(value)) {
            key.append((char) value);
        } else {
            key.append('%')
                    .append(Character.toUpperCase(path.charAt(i + 1)))
                    .append(Character.toUpperCase(path.charAt(i + 2)));
        }
        return i + ESCAPE;
    }

    /** Whether {@code text[i]} starts a well-formed escape, a {@code %} and two hex digits before {@code stop}. */
    private static boolean isEscape(CharSequence text, int i, int stop) {
        return i + 2 < stop && hex(text.charAt(i + 1)) >= 0 && hex(text.charAt(i + 2)) >= 0;
    }

    /** Whether the escape of {@code c} is decoded in a routing key: unreserved, or a sub-delimiter, {@code :}, {@code @}. */
    private static boolean decodesInAKey(int c) {
        return isAsciiLetterOrDigit(c)
                || c == '-'
                || c == '.'
                || c == '_'
                || c == '~'
                || "!$&'()*+,=:@".indexOf(c) >= 0; // no ';': a later decoding would take it for a path parameter
    }

    private static boolean isAsciiLetterOrDigit(int c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /** The value of the ASCII hex digit {@code c}, or -1. */
    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    /** The path of {@code target}, up to {@code end}, with its segments resolved; {@code null} above the root. */
    private static String resolve(String target, int end) {
        var names = new ArrayList<String>();
        boolean trailingSlash = false;
        int start = 1;
        while (start <= end) {
            int slash = segmentEnd(target, start, end);
            Segment segment = segment(target, start, slash);
            if (segment == Segment.NAME) {
                names.add(target.substring(start, slash));
            } else if (segment == Segment.DOT_DOT) {
                if (names.isEmpty()) return null;
                names.removeLast();
            }
            // EMPTY and DOT keep nothing; the last segment, when it is not a name, leaves a trailing slash.
            trailingSlash = slash == end && segment != Segment.NAME;
            start = slash + 1;
        }
        var path = new StringBuilder(end);
        for (String name : names) path.append('/').append(name);
        if (path.isEmpty() || trailingSlash) path.append('/');
        return path.append(target, end, target.length()).toString();
    }

    /** Where the segment that starts at {@code start} ends: the next {@code /}, or {@code end}. */
    private static int segmentEnd(String target, int start, int end) {
        int slash = target.indexOf('/', start);
        return slash < 0 || slash > end ? end : slash;
    }

    /**
     * What {@code target[start, end)} is: a plain {@code .} or {@code ..}, an empty segment, a name, or refused when
     * one of its parts, cut by a backslash or an encoded separator, is a dot segment in any other spelling.
     */
    private static Segment segment(String target, int start, int end) {
        int length = end - start;
        if (length == 0) return Segment.EMPTY;
        if (length == 1 && target.charAt(start) == '.') return Segment.DOT;
        if (length == 2 && target.charAt(start) == '.' && target.charAt(start + 1) == '.') return Segment.DOT_DOT;
        return holdsADotPart(target, start, end) ? Segment.REFUSED : Segment.NAME;
    }

    /**
     * Whether a part of {@code target[start, end)}, cut by a backslash or an encoded separator, is a dot segment in
     * some spelling ({@link #isDotPart}).
     */
    private static boolean holdsADotPart(String target, int start, int end) {
        int part = start;
        int i = start;
        while (i < end) {
            int separator = separator(target, i);
            if (separator > 0) {
                if (isDotPart(target, part, i)) return true;
                i += separator;
                part = i;
            } else {
                i++;
            }
        }
        return isDotPart(target, part, end);
    }

    /** Whether {@code target[from, to)}, its parameters left out, is one or two dots, raw or encoded. */
    private static boolean isDotPart(String target, int from, int to) {
        int parameters = target.indexOf(';', from);
        int stop = parameters < 0 || parameters > to ? to : parameters;
        int dots = 0;
        int i = from;
        while (i < stop) {
            int dot = dot(target, i);
            if (dot == 0) return false;
            dots++;
            i += dot;
        }
        return dots == 1 || dots == 2;
    }

    /** The length of the dot at {@code i}: {@code .} or {@code %2e}; 0 for none. */
    private static int dot(String target, int i) {
        if (target.charAt(i) == '.') return 1;
        return escape(target, i, "%2e") ? ESCAPE : 0;
    }

    /** The length of the separator inside a segment at {@code i}: a backslash, or one encoded, or a slash encoded. */
    private static int separator(String target, int i) {
        if (target.charAt(i) == '\\') return 1;
        return escape(target, i, "%2f") || escape(target, i, "%5c") ? ESCAPE : 0;
    }

    /** Whether the escape {@code escape} starts at {@code i}, in any case; most characters are not even a {@code %}. */
    private static boolean escape(String target, int i, String escape) {
        return target.charAt(i) == '%' && target.regionMatches(true, i, escape, 0, ESCAPE);
    }
}
