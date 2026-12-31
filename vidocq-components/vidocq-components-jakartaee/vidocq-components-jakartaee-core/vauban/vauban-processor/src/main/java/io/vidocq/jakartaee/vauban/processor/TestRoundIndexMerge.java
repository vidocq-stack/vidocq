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
package io.vidocq.jakartaee.vauban.processor;

import io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Properties;
import java.util.TreeMap;

/**
 * Merges into an index the test compilation writes the content of the main compilation's one (vauban#101,
 * BUG-20261210-150). When the tests run, the test output patches the module and its index hides the main one: it must
 * describe the whole module. Line indexes are merged by {@code VaubanProcessor}; this class merges the ones that are
 * not line lists.
 */
final class TestRoundIndexMerge {

    /** The numbered entries of the synthetic metadata: {@code bean.N.*} and {@code observer.N.*}. */
    private static final List<String> NUMBERED = List.of("bean.", "observer.");
    /** The keys whose value is a comma-separated set of class names. */
    private static final String START_EXTENSION = "startExtension.";

    private TestRoundIndexMerge() {}

    /**
     * The synthetic metadata of the module: the main entries at their indexes, then each bean and observer of
     * {@code round} that the main ones do not already hold as many times, renumbered after them; the {@code startExtension.*} sets
     * are united, and {@code bean.count} and {@code observer.count} give the merged numbers. Merging the result again
     * with the same main metadata changes nothing.
     */
    static Properties mergeSynthetic(Properties main, Properties round) {
        var merged = new Properties();
        merged.putAll(main);
        for (String prefix : NUMBERED) {
            mergeNumbered(merged, main, round, prefix);
        }
        for (String key : round.stringPropertyNames()) {
            if (!isNumbered(key)) {
                merged.setProperty(key, mergedValue(key, main.getProperty(key), round.getProperty(key)));
            }
        }
        return merged;
    }

    /**
     * Adds to {@code merged} the entries of {@code round} under {@code prefix} that {@code main} does not hold as many
     * times, renumbered after the main ones, and sets the count when either file declares it. Identical entries are
     * kept as many times as the file with the most has them (BUG-20261205-73).
     */
    private static void mergeNumbered(Properties merged, Properties main, Properties round, String prefix) {
        var present = entries(main, prefix);
        int next = present.isEmpty() ? 0 : present.lastKey() + 1;
        int total = present.size();
        var copiesInMain = new HashMap<Map<String, String>, Integer>();
        present.values().forEach(entry -> copiesInMain.merge(entry, 1, Integer::sum));
        var copiesInRound = new HashMap<Map<String, String>, Integer>();
        for (var entry : entries(round, prefix).values()) {
            if (copiesInRound.merge(entry, 1, Integer::sum) > copiesInMain.getOrDefault(entry, 0)) {
                int index = next++;
                total++;
                entry.forEach((sub, value) -> merged.setProperty(prefix + index + "." + sub, value));
            }
        }
        String count = prefix + "count";
        if (main.containsKey(count) || round.containsKey(count)) {
            merged.setProperty(count, String.valueOf(total));
        }
    }

    /** The value of an unnumbered key: the round's, or for {@code startExtension.*} the union of both sets. */
    private static String mergedValue(String key, String mainValue, String roundValue) {
        if (mainValue == null || !key.startsWith(START_EXTENSION)) {
            return roundValue;
        }
        var union = new LinkedHashSet<>(List.of(mainValue.split(",")));
        union.addAll(List.of(roundValue.split(",")));
        return String.join(",", union);
    }

    /**
     * The enhancement patch of the module: every class either round enhanced, with the annotations the main round
     * added, then those of {@code round} not already there.
     */
    static Map<String, List<AnnotationInfo>> mergeEnhancements(Map<String, List<AnnotationInfo>> main,
            Map<String, List<AnnotationInfo>> round) {
        var merged = new LinkedHashMap<String, List<AnnotationInfo>>();
        main.forEach((target, added) -> merged.put(target, new ArrayList<>(added)));
        round.forEach((target, added) -> {
            var annotations = merged.computeIfAbsent(target, _ -> new ArrayList<>());
            for (var annotation : added) {
                if (!annotations.contains(annotation)) {
                    annotations.add(annotation);
                }
            }
        });
        return merged;
    }

    /**
     * {@code props} as properties text, {@code comment} first, keys sorted and no date: two builds of the same sources
     * write the same bytes, as the processor's own writer does.
     */
    static String sortedText(String comment, Properties props) {
        var out = new java.io.StringWriter();
        try {
            props.store(out, null);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        var lines = new ArrayList<String>();
        out.toString().lines().filter(line -> !line.startsWith("#")).forEach(lines::add);
        java.util.Collections.sort(lines);
        return "# " + comment + "\n" + String.join("\n", lines) + "\n";
    }

    /** The entries of {@code props} under {@code prefix}, by index, each as its keys without the index. */
    private static NavigableMap<Integer, Map<String, String>> entries(Properties props, String prefix) {
        var entries = new TreeMap<Integer, Map<String, String>>();
        for (String key : props.stringPropertyNames()) {
            int dot = key.startsWith(prefix) ? key.indexOf('.', prefix.length()) : -1;
            int index = dot < 0 ? -1 : index(key.substring(prefix.length(), dot));
            if (index >= 0) {
                entries.computeIfAbsent(index, _ -> new TreeMap<>()).put(key.substring(dot + 1), props.getProperty(key));
            }
        }
        return entries;
    }

    /** {@code text} as an entry index, or {@code -1} when it is none ({@code bean.count} has none). */
    private static int index(String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException _) {
            return -1;
        }
    }

    private static boolean isNumbered(String key) {
        for (String prefix : NUMBERED) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
