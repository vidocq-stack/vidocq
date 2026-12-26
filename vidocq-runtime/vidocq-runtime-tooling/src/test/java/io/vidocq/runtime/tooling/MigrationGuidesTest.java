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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The migration guides and the data the tooling reads say the same thing (Vidocq/vidocq#1402): every row of the
 * guides' mapping tables is a {@code feature} row of the data, with the same words, status and anchor, and every
 * {@code feature} row of the data is a row of a guide. The comparison is word for word.
 *
 * <p>Spring Boot, Quarkus and the WildFly concept map have a Status column, which is compared. The Open Liberty,
 * GlassFish and shared server tables have none: their rows are compared on the words and the anchor, and their status
 * must agree with what the guide says in words (see {@link #statusAgreesWithTheWords}).</p>
 */
class MigrationGuidesTest {

    private static final Path PAGES = Path.of("..", "docs", "en", "modules", "ROOT", "pages");

    private static final String SPRING_BOOT = "migrating-from-spring-boot.adoc";
    private static final String QUARKUS = "migrating-from-quarkus.adoc";
    private static final String SERVER = "migrating-from/jakarta-ee-server.adoc";
    private static final String LIBERTY = "migrating-from/open-liberty.adoc";
    private static final String GLASSFISH = "migrating-from/glassfish.adoc";
    private static final String WILDFLY = "migrating-from/wildfly.adoc";
    private static final int NONE = -1;

    /**
     * A table of a guide whose rows are rows of the data. A column is its index in the table, or {@code NONE}.
     * The anchor is the {@code see} column, or {@code fixedAnchor} when the table has none; the status is the
     * {@code status} column, or {@code fixedStatus}, or neither (then it is checked against the words).
     */
    private record Spec(String page, String header, String servers, int feature, int vidocq, int note, int see,
            String fixedAnchor, int status, MigrationStatus fixedStatus) {}

    private static final List<Spec> SPECS = List.of(
            new Spec(SPRING_BOOT, "Spring Boot | Vidocq | Status | See", "all", 0, 1, NONE, 3, null, 2, null),
            new Spec(QUARKUS, "Quarkus | Vidocq | Status | See", "all", 0, 1, NONE, 3, null, 2, null),
            new Spec(WILDFLY, "WildFly | Vidocq | Status | See", "wildfly", 0, 1, NONE, 3, null, 2, null),
            new Spec(LIBERTY, "Liberty feature | Vidocq extension id | Note", "open-liberty", 0, 1, 2, NONE,
                    "features", NONE, null),
            new Spec(GLASSFISH, "GlassFish component | Vidocq | Where", "glassfish", 0, 1, NONE, 2, null, NONE, null),
            new Spec(SERVER, "API | Planned | Until then", "all", 0, NONE, 1, NONE, "no-equivalent-yet", NONE,
                    MigrationStatus.NONE_YET),
            new Spec(SERVER, "Enterprise Beans | CDI under Vidocq", "all", 0, 1, NONE, NONE, "enterprise-beans", NONE,
                    null));

    /** The pages a data file is checked against, by data file. */
    private static final Map<String, List<String>> GUIDES = Map.of(
            "spring-boot", List.of(SPRING_BOOT),
            "quarkus", List.of(QUARKUS),
            "jakarta-ee-server", List.of(SERVER, LIBERTY, GLASSFISH, WILDFLY));

    private record GuideTable(String header, List<List<String>> rows) {}

    /** What a guide says about one row, once its table is read. */
    private record GuideRow(String key, Spec spec, List<String> cells) {}

    // --- the two ways

    @Test
    void everyRowOfTheSpringBootGuideIsInTheDataAndTheOtherWayRound() throws IOException {
        assertEquals(List.of(), compare("spring-boot", MigrationTable.of("spring-boot").rules()));
    }

    @Test
    void everyRowOfTheQuarkusGuideIsInTheDataAndTheOtherWayRound() throws IOException {
        assertEquals(List.of(), compare("quarkus", MigrationTable.of("quarkus").rules()));
    }

    @Test
    void everyRowOfTheServerGuidesIsInTheDataAndTheOtherWayRound() throws IOException {
        Set<MigrationRule> rules = new LinkedHashSet<>();
        for (String server : List.of("open-liberty", "glassfish", "wildfly")) {
            rules.addAll(MigrationTable.of(server).rules());
        }
        assertEquals(List.of(), compare("jakarta-ee-server", List.copyOf(rules)));
    }

    @Test
    void everyGuideTableIsFoundAndNotEmpty() throws IOException {
        for (Spec spec : SPECS) {
            assertTrue(!rows(spec).isEmpty(), spec.page() + ": " + spec.header());
        }
    }

    // --- the anchors

    @Test
    void everyAnchorOfTheDataIsAnIdOfItsGuide() throws IOException {
        List<String> missing = new ArrayList<>();
        Map<String, Set<String>> ids = new LinkedHashMap<>();
        for (String source : MigrationTable.sources()) {
            for (MigrationRule rule : MigrationTable.of(source).rules()) {
                String page = rule.see().substring(0, rule.see().indexOf('#'));
                String id = rule.see().substring(rule.see().indexOf('#') + 1);
                if (!ids.containsKey(page)) {
                    ids.put(page, Files.exists(PAGES.resolve(page)) ? idsOf(read(page)) : Set.of());
                }
                if (!ids.get(page).contains(id)) {
                    missing.add(source + ": " + rule.kind().label() + " " + rule.match() + " -> " + rule.see());
                }
            }
        }
        assertEquals(List.of(), missing);
    }

    @Test
    void everyGuideSaysWhereItsTableIsChecked() throws IOException {
        for (Map.Entry<String, List<String>> data : GUIDES.entrySet()) {
            for (String page : data.getValue()) {
                String text = read(page);
                assertTrue(text.contains("META-INF/vidocq/migration/" + data.getKey() + ".txt"),
                        page + " does not name its data file META-INF/vidocq/migration/" + data.getKey() + ".txt");
            }
        }
    }

    // --- the comparison

    private List<String> compare(String file, List<MigrationRule> rules) throws IOException {
        List<String> problems = new ArrayList<>();
        Map<String, GuideRow> guide = new LinkedHashMap<>();
        for (Spec spec : SPECS) {
            if (!GUIDES.get(file).contains(spec.page())) {
                continue;
            }
            for (List<String> cells : rows(spec)) {
                String key = spec.servers() + " | " + cells.get(spec.feature());
                if (guide.put(key, new GuideRow(key, spec, cells)) != null) {
                    problems.add("two rows of the guides say '" + key + "'");
                }
            }
        }
        Map<String, MigrationRule> data = new LinkedHashMap<>();
        for (MigrationRule rule : rules) {
            if (rule.kind() == MigrationKind.FEATURE) {
                String key = (rule.servers().isEmpty() ? "all" : String.join(",", new TreeSet<>(rule.servers())))
                        + " | " + rule.match();
                data.put(key, rule);
            }
        }
        guide.forEach((key, row) -> {
            MigrationRule rule = data.get(key);
            if (rule == null) {
                problems.add("in " + row.spec().page() + ", not in the data: " + key);
            } else {
                problems.addAll(differences(row, rule));
            }
        });
        data.keySet().stream().filter(key -> !guide.containsKey(key))
                .forEach(key -> problems.add("in the data, not in a guide: " + key));
        return problems;
    }

    private static List<String> differences(GuideRow row, MigrationRule rule) {
        Spec spec = row.spec();
        List<String> cells = row.cells();
        List<String> problems = new ArrayList<>();
        String where = spec.page() + " '" + row.key() + "': ";
        if (spec.vidocq() != NONE && !rule.vidocq().equals(cells.get(spec.vidocq()))) {
            problems.add(where + "Vidocq text differs: guide '" + cells.get(spec.vidocq()) + "', data '"
                    + rule.vidocq() + "'");
        }
        if (spec.note() != NONE && !rule.note().equals(cells.get(spec.note()))) {
            problems.add(where + "note differs: guide '" + cells.get(spec.note()) + "', data '" + rule.note() + "'");
        }
        String anchor = spec.see() == NONE ? spec.page() + "#" + spec.fixedAnchor()
                : anchorOf(cells.get(spec.see()), spec.page());
        if (!rule.see().equals(anchor)) {
            problems.add(where + "anchor differs: guide '" + anchor + "', data '" + rule.see() + "'");
        }
        if (spec.status() != NONE) {
            String word = cells.get(spec.status());
            if (rule.status().label().equals(word)) {
                return problems;
            }
            problems.add(where + "status differs: guide '" + word + "', data '" + rule.status().label() + "'");
        } else if (spec.fixedStatus() != null) {
            if (rule.status() != spec.fixedStatus()) {
                problems.add(where + "status is " + rule.status() + ", the table lists what has none");
            }
        } else if (spec.vidocq() != NONE) {
            problems.addAll(statusAgreesWithTheWords(where, cells.get(spec.vidocq()), rule.status()));
        }
        return problems;
    }

    /**
     * A table with no Status column still says in words when Vidocq has nothing: "none yet" is {@code NONE_YET}, "No
     * equivalent" is {@code NONE_YET}, and {@code NONE_YET} is said as "none" or "no equivalent". Whether the rest
     * is Same or Change is the author's call, and is not checked.
     */
    private static List<String> statusAgreesWithTheWords(String where, String words, MigrationStatus status) {
        String text = words.toLowerCase(Locale.ROOT);
        boolean saysNone = text.startsWith("none") || text.startsWith("no equivalent");
        List<String> problems = new ArrayList<>();
        if ((text.equals("none yet") || text.startsWith("no equivalent")) && status != MigrationStatus.NONE_YET) {
            problems.add(where + "the guide says '" + words + "', the data says " + status);
        }
        if (status == MigrationStatus.NONE_YET && !saysNone) {
            problems.add(where + "the data says NONE_YET, the guide says '" + words + "'");
        }
        return problems;
    }

    /** {@code <<id>>} or {@code xref:page.adoc#id[label]}, as {@code page.adoc#id}. */
    private static String anchorOf(String cell, String page) {
        Matcher local = Pattern.compile("<<([A-Za-z0-9_-]+)>>").matcher(cell);
        if (local.matches()) {
            return page + "#" + local.group(1);
        }
        Matcher xref = Pattern.compile("xref:([^\\[]+#[A-Za-z0-9_-]+)\\[.*]").matcher(cell);
        if (xref.matches()) {
            return xref.group(1);
        }
        throw new IllegalArgumentException("not an anchor: " + cell);
    }

    // --- reading the guides

    private List<List<String>> rows(Spec spec) throws IOException {
        for (GuideTable table : tables(read(spec.page()))) {
            if (table.header().equals(spec.header())) {
                return table.rows();
            }
        }
        throw new IllegalStateException(spec.page() + " has no table '" + spec.header() + "'");
    }

    private static String read(String page) throws IOException {
        return Files.readString(PAGES.resolve(page), StandardCharsets.UTF_8);
    }

    /** The ids a page declares: {@code [#id]}, {@code [#id,role]} and {@code [[id]]}. */
    private static Set<String> idsOf(String adoc) {
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = Pattern.compile("^\\[(?:#|\\[)([A-Za-z0-9_-]+)[],]", Pattern.MULTILINE).matcher(adoc);
        while (m.find()) {
            ids.add(m.group(1));
        }
        return ids;
    }

    /**
     * The tables of a page: every {@code [cols="..."]} followed by {@code |===}. A line that starts with {@code |}
     * holds one cell, or several when they are on the same line, separated by {@code " | "}; a line that does not
     * continues the cell before it.
     */
    private static List<GuideTable> tables(String adoc) {
        List<String> lines = adoc.lines().toList();
        List<GuideTable> tables = new ArrayList<>();
        for (int i = 0; i + 1 < lines.size(); i++) {
            Matcher cols = Pattern.compile("^\\[cols=\"([^\"]+)\".*]$").matcher(lines.get(i));
            if (!cols.matches() || !lines.get(i + 1).equals("|===")) {
                continue;
            }
            int width = cols.group(1).split(",").length;
            List<String> cells = new ArrayList<>();
            int j = i + 2;
            for (; !lines.get(j).equals("|==="); j++) {
                String line = lines.get(j);
                if (line.startsWith("|")) {
                    String body = line.substring(1).strip();
                    boolean trailing = body.endsWith(" |");
                    if (trailing) {
                        body = body.substring(0, body.length() - 2).stripTrailing();
                    }
                    for (String cell : body.split(" \\| ", -1)) {
                        cells.add(cell.strip());
                    }
                    if (trailing) {
                        cells.add("");
                    }
                } else if (!line.isBlank() && !cells.isEmpty()) {
                    cells.set(cells.size() - 1, cells.getLast() + " " + line.strip());
                }
            }
            if (cells.size() % width != 0) {
                // A table of another shape (a cell with a bar in it): not a mapping table, and a spec that names it
                // fails as "no table".
                i = j;
                continue;
            }
            List<List<String>> rows = new ArrayList<>();
            for (int r = width; r < cells.size(); r += width) {
                rows.add(List.copyOf(cells.subList(r, r + width)));
            }
            tables.add(new GuideTable(String.join(" | ", cells.subList(0, width)), rows));
            i = j;
        }
        return tables;
    }
}
