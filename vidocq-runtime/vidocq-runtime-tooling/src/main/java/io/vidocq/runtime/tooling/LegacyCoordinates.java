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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The names of Vidocq 0.5 and their place after 0.5 (Vidocq/vidocq#1477): a brick's groupId, Java module and
 * packages move from {@code io.vidocq.<brick>} to {@code io.vidocq.<family>.<brick>}, the family of its
 * specification ({@code jakartaee}, {@code microprofile}, {@code transport}), and the extensions of
 * {@code io.vidocq.runtime.extensions.jakartaee.core} and {@code .web} share {@code io.vidocq.runtime.extensions.jakartaee}.
 * The repackaged H2 jar loses the word {@code module} from its coordinates (Vidocq/vidocq#764). The rest of
 * {@code io.vidocq.runtime} and the configuration keys keep their names.
 *
 * <p>The one place of that mapping in the tools: the doctor finds the old names with it, its fix and
 * {@code vidocq pom upgrade} rewrite them. It is the mapping of the script that renamed the repository, in its
 * three forms: dotted ({@code io.vidocq.cassini.api}), with slashes ({@code io/vidocq/cassini/}) and as a class
 * descriptor ({@code Lio/vidocq/cassini/...}).</p>
 */
final class LegacyCoordinates {

    private static final Map<String, String> FAMILY = families(Map.of(
            "jakartaee", "vauban champollion cassini foy peano ibarra bodoni mansart noether kerckhoffs tassis",
            "microprofile", "ravel knock dirac heisenberg cervantes cyrano humboldt grimm",
            "transport", "chappe"));

    /** Configuration keys whose segments all look like a package's, which the rule of {@link #isKey} misses. */
    private static final Set<String> KEYS = Set.of("io.vidocq.noether.serialization.allow",
            "io.vidocq.vauban.weaver.attached", "io.vidocq.vauban.weaver.startup");

    private static final String SEPARATOR = "(\\\\{0,2}[./])";
    /** The dotted prefix every Vidocq name starts with. */
    private static final String PREFIX = "io.vidocq.";
    private static final Pattern DOT = Pattern.compile("\\.");
    private static final Pattern NAME = Pattern.compile("(?<!\\w)(L?)io" + SEPARATOR + "vidocq\\2("
            + String.join("|", FAMILY.keySet()) + ")\\b((?:\\.[\\w$-]+)*)");
    private static final Pattern EXTENSIONS = Pattern.compile("(?<!\\w)(L?)io" + SEPARATOR
            + "vidocq\\2runtime\\2extensions\\2jakartaee\\2(core|web)(?![\\w-])");
    private static final String MERGED = "io.vidocq.runtime.extensions.jakartaee";

    /**
     * The coordinates of 0.5 that lost the word {@code module} (Vidocq/vidocq#764): the repackaged H2 jar, its group
     * and its aggregator. The jar and its Java module, {@code com.h2database}, did not change.
     */
    private static final Map<String, String> ARTIFACTS = pairs(
            "io.vidocq.runtime.extensions.module.repackaged", "io.vidocq.runtime.extensions.repackaged",
            "vidocq-runtime-h2-module-repackaged", "vidocq-runtime-h2-repackaged",
            "vidocq-runtime-extensions-module-repackaged", "vidocq-runtime-extensions-repackaged");
    private static final Pattern ARTIFACT = Pattern.compile("(?<![\\w.-])("
            + ARTIFACTS.keySet().stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")(?![\\w-])");

    private LegacyCoordinates() {}

    /** {@code text} with every name of 0.5 moved to its place after 0.5; unchanged when it holds none. */
    static String rewrite(String text) {
        String merged = EXTENSIONS.matcher(text).replaceAll(m -> Matcher.quoteReplacement(m.group(1)
                + String.join(m.group(2), "io", "vidocq", "runtime", "extensions", "jakartaee")));
        String artifacts = ARTIFACT.matcher(merged)
                .replaceAll(m -> Matcher.quoteReplacement(ARTIFACTS.get(m.group(1))));
        return NAME.matcher(artifacts).replaceAll(m -> Matcher.quoteReplacement(moved(m)));
    }

    /**
     * The names of 0.5 {@code text} holds, at the level of a brick or of an extension group, each with its new name,
     * in the order they first appear: {@code io.vidocq.cassini} to {@code io.vidocq.jakartaee.cassini}.
     */
    static Map<String, String> renames(String text) {
        Map<String, String> renames = new LinkedHashMap<>();
        Matcher extensions = EXTENSIONS.matcher(text);
        while (extensions.find()) {
            renames.putIfAbsent(MERGED + "." + extensions.group(3), MERGED);
        }
        Matcher artifacts = ARTIFACT.matcher(text);
        while (artifacts.find()) {
            renames.putIfAbsent(artifacts.group(1), ARTIFACTS.get(artifacts.group(1)));
        }
        Matcher names = NAME.matcher(text);
        while (names.find()) {
            if (!kept(names)) {
                String brick = names.group(3);
                renames.putIfAbsent(PREFIX + brick, PREFIX + FAMILY.get(brick) + "." + brick);
            }
        }
        return Collections.unmodifiableMap(renames);
    }

    private static String moved(MatchResult m) {
        if (kept(m)) {
            return m.group();
        }
        String separator = m.group(2);
        String brick = m.group(3);
        return m.group(1) + String.join(separator, "io", "vidocq", FAMILY.get(brick), brick) + m.group(4);
    }

    /** A configuration key keeps its name: only a dotted name can be one. */
    private static boolean kept(MatchResult m) {
        return ".".equals(m.group(2)) && isKey(PREFIX + m.group(3) + m.group(4), m.group(4));
    }

    /** A configuration key: a segment in camelCase or with a hyphen, before any class name. */
    private static boolean isKey(String whole, String tail) {
        if (KEYS.contains(whole)) {
            return true;
        }
        // The tail matches (\.[\w$-]+)*: no empty segment but the first, so the limit keeps every one.
        String[] segments = DOT.split(tail, -1);
        for (int i = 1; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.isEmpty() || Character.isUpperCase(segment.charAt(0)) || "_$".indexOf(segment.charAt(0)) >= 0) {
                return false;
            }
            if (stripTrailingHyphens(segment).contains("-") || !segment.equals(segment.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static String stripTrailingHyphens(String segment) {
        int end = segment.length();
        while (end > 0 && segment.charAt(end - 1) == '-') {
            end--;
        }
        return segment.substring(0, end);
    }

    /** The pairs of {@code oldAndNew}, an old name then its new one, in order. */
    private static Map<String, String> pairs(String... oldAndNew) {
        Map<String, String> renames = new LinkedHashMap<>();
        for (int i = 0; i < oldAndNew.length; i += 2) {
            renames.put(oldAndNew[i], oldAndNew[i + 1]);
        }
        return Collections.unmodifiableMap(renames);
    }

    private static Map<String, String> families(Map<String, String> bricksByFamily) {
        return bricksByFamily.entrySet().stream()
                .flatMap(e -> Stream.of(e.getValue().split(" ")).map(brick -> Map.entry(brick, e.getKey())))
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
