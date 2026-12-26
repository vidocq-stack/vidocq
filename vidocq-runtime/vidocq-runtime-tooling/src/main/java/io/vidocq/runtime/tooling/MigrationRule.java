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

import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One row of the migration mapping table (Vidocq/vidocq#1402): what is matched in a project that comes from another
 * runtime, how it moves to Vidocq, and where the guide explains it.
 *
 * @param kind    what {@code match} is: a Maven dependency, an import, an annotation, a key, a file, or a guide feature
 * @param match   what is matched, as {@code kind} says
 * @param servers the application servers the row is for ({@code open-liberty}, {@code glassfish}, {@code wildfly});
 *                empty for a row that applies to every source
 * @param status  how it moves
 * @param see     the guide page and anchor that explain it, such as {@code migrating-from-quarkus.adoc#rest}
 * @param vidocq  the Vidocq counterpart, as text
 * @param note    a short remark, empty when there is none
 * @see MigrationTable
 */
public record MigrationRule(MigrationKind kind, String match, Set<String> servers, MigrationStatus status, String see,
        String vidocq, String note) {

    /** The application servers a row may name. */
    static final Set<String> KNOWN_SERVERS = Set.of("open-liberty", "glassfish", "wildfly");

    private static final Pattern SEE_FORMAT = Pattern.compile("[A-Za-z0-9/._-]+\\.adoc#[A-Za-z0-9_-]+");

    public MigrationRule {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(status, "status");
        requireText(match, "match");
        requireText(vidocq, "vidocq");
        servers = Set.copyOf(servers);
        for (String server : servers) {
            if (!KNOWN_SERVERS.contains(server)) {
                throw new IllegalArgumentException("unknown server '" + server + "' (open-liberty, glassfish, wildfly)");
            }
        }
        if (see == null || !SEE_FORMAT.matcher(see).matches()) {
            throw new IllegalArgumentException("see '" + see + "' is not a page and an anchor, such as"
                    + " migrating-from-quarkus.adoc#rest");
        }
        note = note == null ? "" : note;
    }

    /** Whether the row applies to the given application server: it is for every source, or it names it. */
    public boolean appliesTo(String server) {
        return servers.isEmpty() || servers.contains(server);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is empty");
        }
    }
}
