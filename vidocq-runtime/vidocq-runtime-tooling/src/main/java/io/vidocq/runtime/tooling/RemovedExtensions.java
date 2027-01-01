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
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The extensions of 0.5 that the 1.0.0 line no longer publishes (BUG-20270101-10 to -12): Flyway and Liquibase, which
 * VDSMLT replaces. Their artifact resolves nowhere and their Java module exists nowhere, so the catalog, which lists
 * what can be added, no longer names them. The tools still know them: {@code vidocq doctor} names each one the pom
 * declares with what replaces it, and the {@code requires} of its Java module, which javac cannot find;
 * {@code vidocq doctor --fix} takes that {@code requires} away; {@code vidocq extension remove} removes one by its
 * id, a former id or its coordinate, with the lines it wrote in {@code module-info.java}.
 *
 * <p>No fix replaces one: a database that Flyway or Liquibase migrated has a history VDSMLT does not read, so the
 * first start would run every script again, and an application may keep the tool through an extension of its own.
 * The scripts are never touched.</p>
 */
final class RemovedExtensions {

    static final String CHECK = "Removed extensions";
    private static final String GROUP = "io.vidocq.runtime.extensions.essentials";
    private static final String VDSMLT = "migration-vdsmlt";
    private static final String DOCS = "https://doc.vidocq.dev/vidocq/schema-migration.html#";
    private static final Pattern REQUIRES = Pattern.compile("^\\s*requires\\s+(?:static\\s+|transitive\\s+)*"
            + "([\\w.]+)\\s*;", Pattern.MULTILINE);

    /**
     * An extension Vidocq no longer publishes.
     *
     * @param id               its catalog id up to 0.5, which marks its lines in {@code module-info.java}
     * @param formerIds        the ids it had before, up to 0.4.0
     * @param coordinate       its artifact
     * @param module           its Java module
     * @param resourcePackages the resource packages it read, which {@code module-info.java} opened for it
     * @param replacement      the catalog id of the extension that replaces it
     * @param steps            how an application moves to the replacement
     */
    record Removed(String id, List<String> formerIds, ExtensionCoordinate coordinate, String module,
                   List<String> resourcePackages, String replacement, String steps) {

        /** Whether {@code name} is its id, a former id or its coordinate, case ignored. */
        boolean isNamed(String name) {
            String trimmed = name.strip();
            return Stream.concat(Stream.of(id, coordinate.toString()), formerIds.stream())
                    .anyMatch(trimmed::equalsIgnoreCase);
        }
    }

    private static final List<Removed> REMOVED = List.of(
            new Removed("migration-flyway", List.of("flyway-migration"),
                    new ExtensionCoordinate(GROUP, "vidocq-runtime-flyway-migration-extension"),
                    GROUP + ".migration.flyway", List.of("db.migration"), VDSMLT,
                    "VDSMLT runs the same V<version>__<description>.sql scripts but keeps its own history: on a"
                            + " database Flyway migrated, copy flyway_schema_history into vdsmlt_schema_history"
                            + " first, or the first start runs every script again (" + DOCS + "vdsmlt-from-flyway)."
                            + " Then run vidocq extension remove migration-flyway and vidocq extension add "
                            + VDSMLT + "."),
            new Removed("migration-liquibase", List.of("liquibase-migration"),
                    new ExtensionCoordinate(GROUP, "vidocq-runtime-liquibase-migration-extension"),
                    GROUP + ".migration.liquibase", List.of("db.changelog"), VDSMLT,
                    "VDSMLT reads versioned SQL scripts, not changelogs: write the changes as"
                            + " V<version>__<description>.sql scripts in db/migration, and give a database Liquibase"
                            + " migrated a VDSMLT history first (" + DOCS + "liquibase-removed). Then run vidocq"
                            + " extension remove migration-liquibase and vidocq extension add " + VDSMLT + "."));

    private RemovedExtensions() {}

    /** The removed extension {@code name} names: its id, a former id, or its {@code groupId:artifactId}. */
    static Optional<Removed> named(String name) {
        return REMOVED.stream().filter(r -> r.isNamed(name)).findFirst();
    }

    /** The removed extensions {@code pom} declares, in the order of this table. */
    static List<Removed> declared(String pom) {
        List<ExtensionCoordinate> dependencies = PomDependencies.parse(pom);
        return REMOVED.stream().filter(r -> dependencies.contains(r.coordinate())).toList();
    }

    /** The failure of a pom that declares {@code removed}: not fixable, the move is the developer's. */
    static Diagnostic diagnostic(List<Removed> removed) {
        String names = removed.stream()
                .map(r -> r.coordinate() + " (" + r.id() + ") → " + r.replacement())
                .collect(Collectors.joining(", "));
        String steps = removed.stream().map(Removed::steps).collect(Collectors.joining(" "));
        return Diagnostic.fail(CHECK, "no longer published since 1.0.0: " + names,
                "Maven cannot resolve them, so the Extensions check cannot read the project. " + steps
                        + " vidocq doctor --fix does not replace them: only you know which databases they migrated,"
                        + " and an extension of your own may keep the tool; the scripts stay where they are.");
    }

    /**
     * The {@code requires} of {@code moduleInfo} that name the Java module of a removed extension, which no artifact
     * provides any more, each with that extension; in the order of the source.
     */
    static List<Stale> staleRequires(String moduleInfo) {
        List<Stale> stale = new ArrayList<>();
        Matcher m = REQUIRES.matcher(moduleInfo);
        while (m.find()) {
            String module = m.group(1);
            REMOVED.stream().filter(r -> r.module().equals(module)).findFirst()
                    .ifPresent(r -> stale.add(new Stale(module, r)));
        }
        return stale;
    }

    /** A {@code requires} of the Java module of {@code removed}. */
    record Stale(String module, Removed removed) {

        /** How the Module directives check names it. */
        String describe() {
            return "requires " + module + " (" + removed.id() + ", removed in 1.0.0: no artifact provides it)";
        }
    }
}
