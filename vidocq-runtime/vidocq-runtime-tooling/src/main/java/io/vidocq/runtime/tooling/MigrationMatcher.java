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
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Finds the rule of a {@link MigrationTable} that fits what the analysis found (Vidocq/vidocq#1402).
 *
 * <p><b>The most specific rule wins</b>, whatever the order of the rows. A rule that names exactly what was found
 * (no {@code *}) beats a pattern; between two patterns, the one with more literal characters, that is, fewer
 * characters under a {@code *}, beats the other; two rules that are still equal go to the first row of the file.
 * A row of kind {@code feature} is guide text and is never matched.</p>
 *
 * <p>What each kind matches:</p>
 * <ul>
 *   <li>{@code dependency}: {@code groupId:artifactId}; {@code *} stands for any run of characters other than the
 *       colon, so a star in a group id stays in the group id.</li>
 *   <li>{@code config}: the key, without a leading {@code %profile.}; {@code *} stands for any run of characters,
 *       dots and quotes included, so {@code quarkus.datasource."*".jdbc.url} fits a quoted data source name.</li>
 *   <li>{@code import}: the rule is a prefix, on package and class boundaries ({@code org.hibernate} fits
 *       {@code org.hibernate.Session}, not {@code org.hibernatefoo.X}); the longer prefix wins.</li>
 *   <li>{@code annotation}: the fully qualified name.</li>
 *   <li>{@code file}: a name without a slash fits that name in any folder; a pattern with slashes fits the end of a
 *       path, from any folder; {@code *} stays inside one name and {@code **} crosses folders.</li>
 * </ul>
 */
final class MigrationMatcher {

    /** A file rule that fits a path, and the number of folders of the path before the part the rule matched. */
    record FileMatch(MigrationRule rule, int matchedFrom) {}

    /** A rule and how to test it. {@code literal} counts the characters of the match that are not a star. */
    private record Entry(MigrationRule rule, Pattern pattern, boolean wild, int literal, int order) {
        Score score() {
            return new Score(!wild, literal, order);
        }
    }

    /** How well a rule fits: an exact fit first, then more literal characters, then the earlier row. */
    private record Score(boolean exact, int literal, int order) {
        boolean beats(Score other) {
            if (exact != other.exact) {
                return exact;
            }
            if (literal != other.literal) {
                return literal > other.literal;
            }
            return order < other.order;
        }
    }

    private final List<Entry> dependencies = new ArrayList<>();
    private final List<Entry> configs = new ArrayList<>();
    private final List<Entry> imports = new ArrayList<>();
    private final List<Entry> annotations = new ArrayList<>();
    private final List<Entry> files = new ArrayList<>();

    MigrationMatcher(MigrationTable table) {
        int order = 0;
        for (MigrationRule rule : table.rules()) {
            String match = rule.match();
            boolean wild = match.indexOf('*') >= 0;
            int literal = match.length() - (int) match.chars().filter(c -> c == '*').count();
            switch (rule.kind()) {
                case DEPENDENCY -> dependencies.add(new Entry(rule, glob(match, "[^:]*"), wild, literal, order));
                case CONFIG -> configs.add(new Entry(rule, glob(match, ".*"), wild, literal, order));
                case IMPORT -> imports.add(new Entry(rule, glob(match, ".*"), wild, literal, order));
                case ANNOTATION -> annotations.add(new Entry(rule, glob(match, ".*"), wild, literal, order));
                case FILE -> files.add(new Entry(rule, filePattern(match), wild, literal, order));
                case FEATURE -> { /* guide text: nothing to match */ }
            }
            order++;
        }
    }

    /** The rule for a dependency, parent or plugin. */
    Optional<MigrationRule> dependency(String groupId, String artifactId) {
        String coordinates = groupId + ':' + artifactId;
        return best(dependencies, e -> e.pattern().matcher(coordinates).matches());
    }

    /** The rule for a configuration key; a leading {@code %profile.} is not part of the key. */
    Optional<MigrationRule> config(String key) {
        String bare = key;
        if (key.startsWith("%")) {
            int dot = key.indexOf('.');
            bare = dot < 0 ? key : key.substring(dot + 1);
        }
        String name = bare;
        return best(configs, e -> e.pattern().matcher(name).matches());
    }

    /** The rule for an import, a package, a class or a static member. */
    Optional<MigrationRule> importOf(String name) {
        return best(imports, e -> prefixOf(e, name) || (e.wild() && e.pattern().matcher(name).matches()));
    }

    /** The rule for an annotation, by its fully qualified name. */
    Optional<MigrationRule> annotation(String qualifiedName) {
        return best(annotations, e -> e.pattern().matcher(qualifiedName).matches());
    }

    /** The rule for a file, by its path relative to the project, with forward slashes. */
    Optional<FileMatch> file(String relativePath) {
        String[] segments = relativePath.split("/");
        Entry best = null;
        int bestFrom = 0;
        for (Entry entry : files) {
            int from = fileMatchStart(entry, segments);
            if (from >= 0 && (best == null || entry.score().beats(best.score()))) {
                best = entry;
                bestFrom = from;
            }
        }
        return best == null ? Optional.empty() : Optional.of(new FileMatch(best.rule(), bestFrom));
    }

    private static boolean prefixOf(Entry entry, String name) {
        String match = entry.rule().match();
        return !entry.wild() && (name.equals(match) || name.startsWith(match + '.'));
    }

    /** The index of the segment the rule starts to match at, or -1. */
    private static int fileMatchStart(Entry entry, String[] segments) {
        if (entry.rule().match().indexOf('/') < 0) {
            return entry.pattern().matcher(segments[segments.length - 1]).matches() ? segments.length - 1 : -1;
        }
        for (int from = 0; from < segments.length; from++) {
            if (entry.pattern().matcher(String.join("/", Arrays.copyOfRange(segments, from,
                    segments.length))).matches()) {
                return from;
            }
        }
        return -1;
    }

    private static Optional<MigrationRule> best(List<Entry> entries, Predicate<Entry> fits) {
        Entry best = null;
        for (Entry entry : entries) {
            if (fits.test(entry) && (best == null || entry.score().beats(best.score()))) {
                best = entry;
            }
        }
        return best == null ? Optional.empty() : Optional.of(best.rule());
    }

    /** A pattern where each {@code *} of the match is {@code star}. */
    private static Pattern glob(String match, String star) {
        StringBuilder regex = new StringBuilder();
        int start = 0;
        for (int i = 0; i <= match.length(); i++) {
            if (i == match.length() || match.charAt(i) == '*') {
                if (i > start) {
                    regex.append(Pattern.quote(match.substring(start, i)));
                }
                if (i < match.length()) {
                    regex.append(star);
                }
                start = i + 1;
            }
        }
        return Pattern.compile(regex.toString());
    }

    /** A path pattern: {@code *} inside one name, {@code **} across folders, {@code a/**} for what is below a. */
    private static Pattern filePattern(String match) {
        StringBuilder regex = new StringBuilder();
        int i = 0;
        while (i < match.length()) {
            if (match.startsWith("**/", i)) {
                regex.append("(?:.*/)?");
                i += 3;
            } else if (match.startsWith("**", i)) {
                regex.append(".*");
                i += 2;
            } else if (match.charAt(i) == '*') {
                regex.append("[^/]*");
                i++;
            } else {
                int next = i;
                while (next < match.length() && match.charAt(next) != '*') {
                    next++;
                }
                regex.append(Pattern.quote(match.substring(i, next)));
                i = next;
            }
        }
        return Pattern.compile(regex.toString());
    }
}
