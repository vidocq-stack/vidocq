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
package io.vidocq.jakartaee.cassini.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JAX-RS 4.0 URI template (§3.1.1 / §3.7).
 *
 * <p>Supports:</p>
 * <ul>
 *   <li>literal segments: {@code /foo/bar}</li>
 *   <li>default parameters: {@code /{id}} (regex {@code [^/]+})</li>
 *   <li>constrained parameters: {@code /{id:[0-9]+}} or {@code /{path:.*}}</li>
 * </ul>
 *
 * <p>Exposes the three specificity metrics used for best-match selection
 * (§3.7.2):</p>
 * <ol>
 *   <li>{@link #literalChars()} — uncaptured (literal) characters</li>
 *   <li>{@link #totalCaptures()} — total number of capturing groups</li>
 *   <li>{@link #defaultCaptures()} — capturing groups using the default regex</li>
 * </ol>
 *
 * <p>A template whose parameters all take the default expression is matched without the regex, segment by segment
 * and in linear time, with the result the regex gives (§3.7.3: greedy groups). The regex backtracked cubically on a
 * path that does not match when a segment holds several parameters ({@code {year}-{month}-{day}}): minutes of CPU
 * for one request (vidocq-security-scans#135, scan finding {@code 20261203-F24}). A template with an expression of
 * its own keeps the regex, which may read the path only so many times ({@link BoundedPath}).</p>
 */
public final class UriTemplate {

    private static final String DEFAULT_REGEX = "[^/]+";

    private final String template;
    /** Reads the values of the parameters from a path: segment by segment, or with the regex. */
    private final Values values;
    /** Logical parameter names (in order, with duplicates). */
    private final List<String> paramNames;
    /** Deduplicated logical names (order of first appearance). */
    private final List<String> uniqParamNames;
    private final int literalChars;
    private final int totalCaptures;
    private final int defaultCaptures;

    private UriTemplate(String template, Values values, List<String> paramNames, List<String> uniqParamNames,
                        int literalChars, int totalCaptures, int defaultCaptures) {
        this.template = template;
        this.values = values;
        this.paramNames = paramNames;
        this.uniqParamNames = uniqParamNames;
        this.literalChars = literalChars;
        this.totalCaptures = totalCaptures;
        this.defaultCaptures = defaultCaptures;
    }

    public static UriTemplate compile(String template) {
        String t = normalize(template);
        StringBuilder regex = new StringBuilder("^");
        List<String> names = new ArrayList<>();   // logical, with duplicates
        List<String> groups = new ArrayList<>();  // regex group names, unique
        // The template as literal pieces and parameters (null), for the matcher without regex.
        List<String> pieces = new ArrayList<>();
        StringBuilder literal = new StringBuilder();
        // §3.7: the same parameter may appear several times (e.g. /{id}/{id}/{id}).
        // Each occurrence captures independently to feed List<String> @PathParam.
        java.util.Map<String, Integer> seen = new java.util.HashMap<>();
        int literals = 0;
        int total = 0;
        int defaults = 0;

        int i = 0;
        while (i < t.length()) {
            char c = t.charAt(i);
            if (c == '{') {
                int end = findClosingBrace(t, i);
                if (end < 0) throw new IllegalArgumentException("Unclosed '{' in template: " + template);
                String inside = t.substring(i + 1, end).trim();
                int colon = inside.indexOf(':');
                String name;
                String paramRegex;
                if (colon < 0) {
                    name = inside;
                    paramRegex = DEFAULT_REGEX;
                    defaults++;
                } else {
                    name = inside.substring(0, colon).trim();
                    paramRegex = inside.substring(colon + 1).trim();
                }
                if (name.isEmpty()) throw new IllegalArgumentException("Empty param name in template: " + template);
                seen.merge(name, 1, Integer::sum);
                names.add(name);
                // Positional group name p0, p1, p2… — valid in Java regex (alphanum only)
                String groupName = "p" + total;
                groups.add(groupName);
                total++;
                regex.append("(?<").append(groupName).append(">").append(paramRegex).append(")");
                pieces.add(literal.toString());
                pieces.add(null);
                literal.setLength(0);
                i = end + 1;
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
                literal.append(c);
                literals++;
                i++;
            }
        }
        regex.append("$");
        pieces.add(literal.toString());
        List<String> uniq = new ArrayList<>(new java.util.LinkedHashSet<>(names));
        Values values = defaults == total ? new SegmentValues(Segment.of(pieces))
                : new RegexValues(Pattern.compile(regex.toString()), List.copyOf(groups));
        return new UriTemplate(t, values, List.copyOf(names), List.copyOf(uniq), literals, total, defaults);
    }

    /** Returns multi-valued path params (multiple occurrences of the same name → List). */
    public Optional<Map<String, List<String>>> match(String path) {
        if (paramNames.isEmpty()) {
            // A template without parameter is its own literal, quoted character by character in
            // the regex: a string comparison decides, without a Matcher per request.
            return template.equals(path) ? Optional.of(Map.of()) : Optional.empty();
        }
        return values.of(path).map(found -> {
            Map<String, List<String>> params = new LinkedHashMap<>();
            for (int i = 0; i < paramNames.size(); i++) {
                params.computeIfAbsent(paramNames.get(i), k -> new ArrayList<>()).add(found.get(i));
            }
            return params;
        });
    }

    /** Reads the values of the parameters of a template from a path. */
    private sealed interface Values permits SegmentValues, RegexValues {
        /** The values of the parameters, in order; empty when {@code path} does not match. */
        Optional<List<String>> of(String path);
    }

    /** The parameters all take the default expression: segment by segment, in linear time ({@link Segment}). */
    private static final class SegmentValues implements Values {
        private final Segment[] segments;

        SegmentValues(Segment[] segments) {
            this.segments = segments;
        }

        @Override
        public Optional<List<String>> of(String path) {
            return Segment.match(segments, path);
        }
    }

    /** A parameter has an expression of its own: the regex, over a path it may read only so many times. */
    private static final class RegexValues implements Values {
        private final Pattern pattern;
        /** Capturing group names in the regex (unique, parallel to the parameter names). */
        private final List<String> groupNames;

        RegexValues(Pattern pattern, List<String> groupNames) {
            this.pattern = pattern;
            this.groupNames = groupNames;
        }

        @Override
        public Optional<List<String>> of(String path) {
            Matcher m = pattern.matcher(new BoundedPath(path));
            try {
                if (!m.matches()) return Optional.empty();
            } catch (BoundedPath.Exhausted _) {
                // An expression that reads the path that many times only backtracks over a path it does not match.
                return Optional.empty();
            }
            List<String> found = new ArrayList<>(groupNames.size());
            for (String group : groupNames) found.add(m.group(group));
            return Optional.of(found);
        }
    }

    public String template() { return template; }
    public List<String> paramNames() { return uniqParamNames; }
    public int literalChars() { return literalChars; }
    public int totalCaptures() { return totalCaptures; }
    public int defaultCaptures() { return defaultCaptures; }

    private static int findClosingBrace(String s, int from) {
        int depth = 0;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static String normalize(String raw) {
        if (raw == null || raw.isEmpty() || "/".equals(raw)) return "/";
        String s = raw.startsWith("/") ? raw : "/" + raw;
        if (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * One segment of a template whose parameters all take the default expression {@code [^/]+}: its literal pieces
     * and its parameters ({@code null}), in order. A parameter never spans a {@code /}, so a path matches when it has
     * as many segments and each of them matches its own; the greedy choice in one segment is the regex's, whatever
     * the others hold.
     */
    private static final class Segment {

        private final String[] pieces;

        private Segment(String[] pieces) {
            this.pieces = pieces;
        }

        /** The segments of the pieces of a template, cut at each {@code /} of its literals. */
        static Segment[] of(List<String> templatePieces) {
            List<Segment> out = new ArrayList<>();
            List<String> current = new ArrayList<>();
            for (String piece : templatePieces) {
                if (piece == null) {
                    current.add(null);
                    continue;
                }
                int from = 0;
                int slash = piece.indexOf('/');
                while (slash >= 0) {
                    addLiteral(current, piece.substring(from, slash));
                    out.add(new Segment(current.toArray(String[]::new)));
                    current = new ArrayList<>();
                    from = slash + 1;
                    slash = piece.indexOf('/', from);
                }
                addLiteral(current, piece.substring(from));
            }
            out.add(new Segment(current.toArray(String[]::new)));
            return out.toArray(Segment[]::new);
        }

        private static void addLiteral(List<String> pieces, String literal) {
            if (!literal.isEmpty()) pieces.add(literal);
        }

        /** The values of the parameters, in order; empty when {@code path} does not match. */
        static Optional<List<String>> match(Segment[] segments, String path) {
            List<String> values = new ArrayList<>();
            int from = 0;
            for (int s = 0; s < segments.length; s++) {
                int end = path.indexOf('/', from);
                boolean lastOfPath = end < 0;
                if (lastOfPath) end = path.length();
                if (lastOfPath != (s == segments.length - 1) || !segments[s].match(path, from, end, values)) {
                    return Optional.empty();
                }
                from = end + 1;
            }
            return Optional.of(values);
        }

        /** Matches {@code path[from, to)}, adding the values of its parameters; false when it does not match. */
        private boolean match(String path, int from, int to, List<String> values) {
            int length = to - from;
            if (pieces.length == 0) return length == 0;
            if (pieces.length == 1) {
                String only = pieces[0];
                if (only != null) return length == only.length() && path.startsWith(only, from);
                if (length == 0) return false;
                values.add(path.substring(from, to));
                return true;
            }
            boolean[][] matches = suffixes(path, from, length);
            if (!matches[0][0]) return false;
            int at = 0;
            for (int p = 0; p < pieces.length; p++) {
                if (pieces[p] != null) {
                    at += pieces[p].length();
                    continue;
                }
                // §3.7.3: greedy, the longest value that lets the rest of the segment match.
                int end = length;
                while (!matches[p + 1][end]) end--;
                values.add(path.substring(from + at, from + end));
                at = end;
            }
            return true;
        }

        /**
         * {@code matches[p][o]}: the pieces from {@code p} match the segment from offset {@code o} to its end. One pass
         * per piece, from the last: a parameter matches from {@code o} when the rest matches somewhere after it.
         */
        private boolean[][] suffixes(String path, int from, int length) {
            boolean[][] matches = new boolean[pieces.length + 1][length + 1];
            matches[pieces.length][length] = true;
            for (int p = pieces.length - 1; p >= 0; p--) {
                String literal = pieces[p];
                boolean[] rest = matches[p + 1];
                boolean[] here = matches[p];
                if (literal == null) {
                    boolean restAfter = false;
                    for (int o = length; o >= 0; o--) {
                        here[o] = restAfter;
                        restAfter |= rest[o];
                    }
                } else {
                    for (int o = 0; o + literal.length() <= length; o++) {
                        here[o] = rest[o + literal.length()] && path.startsWith(literal, from + o);
                    }
                }
            }
            return matches;
        }
    }

    /**
     * The path as the regex of a template with expressions of its own reads it: at most {@link #READS_PER_CHAR}
     * reads per character, past which the regex is only backtracking over a path it does not match. A match reads
     * each character a few times; a cubic backtracking reads it millions of times.
     */
    static final class BoundedPath implements CharSequence {

        static final int READS_PER_CHAR = 64;
        private static final int READS_FLOOR = 4096;

        /** Thrown, without a stack trace, once the reads are spent. */
        static final class Exhausted extends RuntimeException {
            @SuppressWarnings("StaticAssignmentOfThrowable") // no stack trace and no cause: nothing in it depends on the thrower
            private static final Exhausted INSTANCE = new Exhausted();

            private Exhausted() {
                super("The path was read too many times", null, false, false);
            }
        }

        private final String path;
        private long reads;

        BoundedPath(String path) {
            this.path = path;
            this.reads = (long) READS_PER_CHAR * path.length() + READS_FLOOR;
        }

        @Override public int length() { return path.length(); }

        @Override public char charAt(int index) {
            if (--reads < 0) throw Exhausted.INSTANCE;
            return path.charAt(index);
        }

        @Override public CharSequence subSequence(int start, int end) { return path.subSequence(start, end); }

        @Override public String toString() { return path; }
    }
}
