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
package io.vidocq.runtime.soak.driver;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One line of the series: the measures taken {@code seconds} after the start. A measure that was not taken at that
 * moment (the live heap is read every tenth minute only) is absent.
 */
public record Sample(long seconds, Map<String, Double> values) {

    public Sample {
        values = java.util.Collections.unmodifiableMap(new TreeMap<>(values));
    }

    public Sample(long seconds) {
        this(seconds, Map.of());
    }

    public Sample with(String name, double value) {
        Map<String, Double> copy = new TreeMap<>(values);
        copy.put(name, value);
        return new Sample(seconds, copy);
    }

    public boolean has(String name) {
        return values.containsKey(name);
    }

    public double get(String name) {
        return values.getOrDefault(name, 0.0);
    }

    /** The series as CSV, one column per measure met in any sample. */
    public static String toCsv(List<Sample> samples) {
        Set<String> names = new LinkedHashSet<>();
        samples.forEach(s -> names.addAll(s.values.keySet()));
        StringBuilder csv = new StringBuilder("seconds");
        names.forEach(n -> csv.append(',').append(n));
        csv.append('\n');
        for (Sample sample : samples) {
            csv.append(sample.seconds);
            for (String name : names) {
                csv.append(',');
                if (sample.has(name)) {
                    csv.append(sample.get(name));
                }
            }
            csv.append('\n');
        }
        return csv.toString();
    }

    public static List<Sample> parseCsv(String csv) {
        List<Sample> samples = new ArrayList<>();
        List<String> lines = csv.lines().toList();
        String[] names = lines.getFirst().split(",", -1);
        for (int i = 1; i < lines.size(); i++) {
            String[] cells = lines.get(i).split(",", -1);
            Map<String, Double> values = new TreeMap<>();
            for (int c = 1; c < cells.length && c < names.length; c++) {
                if (!cells[c].isEmpty()) {
                    values.put(names[c], Double.parseDouble(cells[c]));
                }
            }
            samples.add(new Sample(Long.parseLong(cells[0]), values));
        }
        return samples;
    }
}
