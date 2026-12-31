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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jakarta REST 4.0 §3.7.3: a template variable is a greedy {@code [^/]+} group. Several of them in one segment made
 * {@code java.util.regex} backtrack cubically on a path that does not match: {@code /reports/{year}-{month}-{day}}
 * took about 300 s of CPU on an 8 KiB path of dashes, before any filter or authentication
 * (vidocq-security-scans#135, scan finding {@code 20261203-F24}). The templates whose variables all take the default
 * expression are now matched in linear time with the result the regex gives; the others keep the regex, with a
 * bound on the characters it reads.
 */
class UriTemplateBacktrackingTest {

    /** The HTTP/1.1 bound of Chappe on a request target, about 8 KiB. */
    private static final int LONGEST_PATH = 8150;

    private static final Duration FAST = Duration.ofSeconds(1);

    @ParameterizedTest
    @ValueSource(strings = {"/reports/{year}-{month}-{day}", "/files/{name}.{ext}", "/{a}-{b}-{c}-{d}"})
    void aPathThatDoesNotMatchIsRefusedInLinearTime(String template) {
        UriTemplate t = UriTemplate.compile(template);
        String prefix = template.substring(0, template.indexOf('{'));
        char filler = template.contains(".") ? '.' : '-';
        String path = prefix + String.valueOf(filler).repeat(LONGEST_PATH - prefix.length() - 2) + "/x";
        assertTimeoutPreemptively(FAST, () -> assertTrue(t.match(path).isEmpty()));
    }

    @Test
    void aTemplateWithItsOwnExpressionsIsBoundedToo() {
        UriTemplate t = UriTemplate.compile("/reports/{year:.+}-{month:.+}-{day:.+}/edit");
        String path = "/reports/" + "-".repeat(LONGEST_PATH - 11) + "/x";
        assertTimeoutPreemptively(FAST, () -> assertTrue(t.match(path).isEmpty()));
    }

    @Test
    void aLongPathThatMatchesAnExpressionStillMatches() {
        String files = "a/".repeat(4000) + "c.txt";
        assertEquals(List.of(files), UriTemplate.compile("/files/{path:.*}").match("/files/" + files)
                .orElseThrow().get("path"));
        String parents = "a1/".repeat(2000) + "a1";
        Map<String, List<String>> edit = UriTemplate.compile("/{a:.+}/{b:.+}/edit")
                .match("/" + parents + "/b/edit").orElseThrow();
        assertEquals(List.of(parents), edit.get("a"));
        assertEquals(List.of("b"), edit.get("b"));
    }

    @Test
    void theGreedyResultOfTheRegexIsKept() {
        assertEquals(Map.of("a", List.of("x-y"), "b", List.of("z")),
                UriTemplate.compile("/{a}-{b}").match("/x-y-z").orElseThrow());
        assertEquals(Map.of("a", List.of("xy"), "b", List.of("z")),
                UriTemplate.compile("/{a}{b}").match("/xyz").orElseThrow());
        assertEquals(Map.of("year", List.of("2026"), "month", List.of("12"), "day", List.of("10")),
                UriTemplate.compile("/reports/{year}-{month}-{day}").match("/reports/2026-12-10").orElseThrow());
        assertEquals(Map.of("id", List.of("1", "2")), UriTemplate.compile("/{id}/{id}").match("/1/2").orElseThrow());
    }

    /** The matcher against the regex Cassini compiled before, on many short paths over a small alphabet. */
    @ParameterizedTest
    @ValueSource(strings = {"/reports/{year}-{month}-{day}", "/{a}-{b}", "/{a}{b}", "/files/{name}.{ext}",
            "/x/{a}/y/{b}", "/{a}", "/a{b}c/{d}", "/{id}/{id}", "/users/{uid}/posts/{pid}", "/{a}/-/{b}-",
            "/{a}{b}{c}", "/-{a}--{b}"})
    void everyPathGetsWhatTheRegexGives(String template) {
        UriTemplate t = UriTemplate.compile(template);
        Reference reference = Reference.compile(template);
        Random random = new Random(template.hashCode());
        String alphabet = "ab-./xy";
        for (int n = 0; n < 20_000; n++) {
            StringBuilder path = new StringBuilder("/");
            int length = random.nextInt(14);
            for (int i = 0; i < length; i++) path.append(alphabet.charAt(random.nextInt(alphabet.length())));
            String p = path.toString();
            assertEquals(reference.match(p), t.match(p), () -> template + " on " + p);
        }
    }

    /** The regex of {@code UriTemplate.compile} up to BUG-20261210-36, default variables only. */
    private record Reference(Pattern pattern, List<String> names) {
        static Reference compile(String template) {
            StringBuilder regex = new StringBuilder("^");
            List<String> names = new ArrayList<>();
            int i = 0;
            while (i < template.length()) {
                char c = template.charAt(i);
                if (c == '{') {
                    int end = template.indexOf('}', i);
                    regex.append("(?<p").append(names.size()).append(">[^/]+)");
                    names.add(template.substring(i + 1, end));
                    i = end + 1;
                } else {
                    regex.append(Pattern.quote(String.valueOf(c)));
                    i++;
                }
            }
            return new Reference(Pattern.compile(regex.append('$').toString()), names);
        }

        Optional<Map<String, List<String>>> match(String path) {
            Matcher m = pattern.matcher(path);
            if (!m.matches()) return Optional.empty();
            Map<String, List<String>> params = new LinkedHashMap<>();
            for (int i = 0; i < names.size(); i++) {
                params.computeIfAbsent(names.get(i), _ -> new ArrayList<>()).add(m.group("p" + i));
            }
            return Optional.of(params);
        }
    }
}
