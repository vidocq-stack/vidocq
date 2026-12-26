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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The migration mapping table (Vidocq/vidocq#1402): for a runtime a project comes from, what each of its features,
 * dependencies, imports, annotations, configuration keys and files becomes in Vidocq, and whether it moves as it is,
 * changes shape, or has no equivalent yet.
 *
 * <p>The data is kept in one place, {@code META-INF/vidocq/migration/<file>.txt}, a line-oriented text the header of
 * each file documents. The guides print their "At a glance" tables from the same words, and
 * {@code MigrationGuidesTest} fails when a guide and the data disagree. The five sources are Spring Boot, Quarkus and
 * the three application servers, Open Liberty, GlassFish and WildFly; the servers share one file, whose rows name
 * the servers they are for.</p>
 */
public final class MigrationTable {

    private static final String DIRECTORY = "/META-INF/vidocq/migration/";
    private static final String SPRING_BOOT = "spring-boot";
    private static final String QUARKUS = "quarkus";
    private static final String SHARED = "jakarta-ee-server";
    private static final List<String> SERVERS = List.of("open-liberty", "glassfish", "wildfly");
    private static final List<String> SOURCES = List.of(SPRING_BOOT, QUARKUS, SHARED, "open-liberty", "glassfish",
            "wildfly");
    private static final String SEPARATOR = " \\| ";

    private final String source;
    private final List<MigrationRule> rules;

    private MigrationTable(String source, List<MigrationRule> rules) {
        this.source = source;
        this.rules = List.copyOf(rules);
    }

    /**
     * The sources the table knows, in the order of the guides: {@code spring-boot}, {@code quarkus},
     * {@code jakarta-ee-server} (what the three servers share), then {@code open-liberty}, {@code glassfish} and
     * {@code wildfly}.
     */
    public static List<String> sources() {
        return SOURCES;
    }

    /**
     * The rules of a source, in the order of the file. {@code spring-boot} and {@code quarkus} have a file each.
     * {@code jakarta-ee-server} is the rows every server shares; an application server is those rows and its own.
     *
     * @throws IllegalArgumentException when the source is unknown, with the known ones
     */
    public static MigrationTable of(String source) {
        if (source == null || !SOURCES.contains(source)) {
            throw new IllegalArgumentException("unknown source '" + source + "' (" + String.join(", ", SOURCES) + ")");
        }
        if (SHARED.equals(source)) {
            return new MigrationTable(source, read(SHARED).rules.stream().filter(r -> r.servers().isEmpty()).toList());
        }
        if (SERVERS.contains(source)) {
            return new MigrationTable(source, read(SHARED).rules.stream().filter(r -> r.appliesTo(source)).toList());
        }
        return new MigrationTable(source, read(source).rules);
    }

    /** The source this table was read for. */
    public String source() {
        return source;
    }

    /** The rules, in the order of the file; the list cannot be changed. */
    public List<MigrationRule> rules() {
        return rules;
    }

    private static MigrationTable read(String file) {
        String resource = DIRECTORY + file + ".txt";
        try (InputStream in = MigrationTable.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException(resource + " is missing from the Vidocq tooling");
            }
            List<String> lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toList();
            return parse(file, lines);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + resource, e);
        }
    }

    /** Parses the lines of one file; the name is only for the error messages. */
    static MigrationTable parse(String name, List<String> lines) {
        List<MigrationRule> rules = new ArrayList<>();
        Map<String, Integer> firstSeen = new HashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            int number = i + 1;
            MigrationRule rule;
            try {
                rule = parseRule(line);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(name + ":" + number + ": " + e.getMessage(), e);
            }
            String key = rule.kind() + "\u0000" + rule.match() + "\u0000" + new TreeSet<>(rule.servers());
            Integer first = firstSeen.putIfAbsent(key, number);
            if (first != null) {
                throw new IllegalArgumentException(name + ":" + number + ": duplicate " + rule.kind().label()
                        + " row '" + rule.match() + "' (first on line " + first + ")");
            }
            rules.add(rule);
        }
        return new MigrationTable(name, rules);
    }

    private static MigrationRule parseRule(String line) {
        String[] fields = line.strip().split(SEPARATOR, -1);
        if (fields.length != 6 && fields.length != 7) {
            throw new IllegalArgumentException("expected 6 or 7 columns separated by ' | ' (kind, match, servers,"
                    + " status, see, vidocq, note), found " + fields.length);
        }
        for (int i = 0; i < fields.length; i++) {
            fields[i] = fields[i].strip();
        }
        return new MigrationRule(MigrationKind.ofLabel(fields[0]), fields[1], servers(fields[2]),
                MigrationStatus.ofName(fields[3]), fields[4], fields[5], fields.length == 7 ? fields[6] : "");
    }

    private static Set<String> servers(String field) {
        if ("all".equals(field)) {
            return Set.of();
        }
        Set<String> servers = new LinkedHashSet<>();
        for (String server : field.split(",", -1)) {
            servers.add(server.strip());
        }
        return servers;
    }
}
