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
package io.vidocq.runtime.cli.update;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The order of Vidocq versions, as Maven orders them (BUG-20270101-56): the numbers of {@code major.minor.patch}
 * first, then the qualifier after the first {@code -}, a pre-release before its release
 * ({@code 1.0.0-RC1 < 1.0.0-RC2 < 1.0.0}), a {@code -SNAPSHOT} before what it builds ({@code 1.0.0-RC1-SNAPSHOT <
 * 1.0.0-RC1}, {@code 1.0.0-SNAPSHOT < 1.0.0}) and the numbers of a qualifier compared as numbers
 * ({@code RC2 < RC10}).
 *
 * <p>The qualifier is read as tokens, a word or a number each: {@code alpha}/{@code a} &lt; {@code beta}/{@code b}
 * &lt; {@code milestone}/{@code m} &lt; {@code rc}/{@code cr} &lt; {@code snapshot} &lt; the release (no token,
 * {@code ga}, {@code final}) &lt; {@code sp} &lt; any other word, those in alphabetical order; a number follows a
 * word, and a missing token is the release.</p>
 */
final class VersionOrder {

    private static final Pattern TOKEN = Pattern.compile("\\d+|[a-z]+");
    private static final int RELEASE = 5;
    private static final int OTHER = 7;
    private static final Map<String, Integer> RANKS = Map.ofEntries(
            Map.entry("alpha", 0), Map.entry("a", 0), Map.entry("beta", 1), Map.entry("b", 1),
            Map.entry("milestone", 2), Map.entry("m", 2), Map.entry("rc", 3), Map.entry("cr", 3),
            Map.entry("snapshot", 4), Map.entry("ga", RELEASE), Map.entry("final", RELEASE), Map.entry("sp", 6));

    private VersionOrder() {}

    /** Negative, zero or positive as {@code a} is before, equal to or after {@code b}. */
    static int compare(String a, String b) {
        String[] x = a.split("-", 2);
        String[] y = b.split("-", 2);
        int c = Arrays.compare(numbers(x[0], y[0]), numbers(y[0], x[0]));
        return c != 0 ? c : compareQualifiers(tokens(x), tokens(y));
    }

    /** The numbers of {@code base}, padded with zeros to as many as {@code other} has: {@code 1.0} is {@code 1.0.0}. */
    private static int[] numbers(String base, String other) {
        String[] parts = base.split("\\.", -1);
        int[] out = new int[Math.max(parts.length, other.split("\\.", -1).length)];
        for (int i = 0; i < parts.length; i++) {
            out[i] = !parts[i].isEmpty() && parts[i].chars().allMatch(Character::isDigit) ? Integer.parseInt(parts[i])
                    : 0;
        }
        return out;
    }

    private static List<String> tokens(String[] version) {
        List<String> out = new ArrayList<>();
        if (version.length > 1) {
            Matcher m = TOKEN.matcher(version[1].toLowerCase(Locale.ROOT));
            while (m.find()) {
                out.add(m.group());
            }
        }
        return out;
    }

    private static int compareQualifiers(List<String> x, List<String> y) {
        for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
            int c = compareTokens(i < x.size() ? x.get(i) : "", i < y.size() ? y.get(i) : "");
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    /** Two tokens of a qualifier; an empty one for a missing one, which stands for the release. */
    private static int compareTokens(String a, String b) {
        boolean aNumber = !a.isEmpty() && Character.isDigit(a.charAt(0));
        boolean bNumber = !b.isEmpty() && Character.isDigit(b.charAt(0));
        if (aNumber && bNumber) {
            return new BigInteger(a).compareTo(new BigInteger(b));
        }
        if (aNumber || bNumber) {
            return aNumber ? 1 : -1;
        }
        int c = Integer.compare(rank(a), rank(b));
        return c != 0 || rank(a) != OTHER ? c : a.compareTo(b);
    }

    private static int rank(String word) {
        return word.isEmpty() ? RELEASE : RANKS.getOrDefault(word, OTHER);
    }
}
