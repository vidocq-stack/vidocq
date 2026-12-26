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

/**
 * One thing the migration analysis found in a project, and what it becomes in Vidocq (Vidocq/vidocq#1402).
 *
 * @param file        the file, relative to the project directory, with forward slashes
 * @param line        the line, 1-based, or 0 when the finding is about the whole file
 * @param kind        what was matched: a dependency, an import, an annotation, a configuration key or a file
 * @param status      how it moves to Vidocq
 * @param what        what was found, in words, such as {@code dependency org.flywaydb:flyway-core}
 * @param counterpart the Vidocq counterpart, as the mapping table words it
 * @param see         the guide page and anchor that explain it
 */
public record MigrationFinding(String file, int line, MigrationKind kind, MigrationStatus status, String what,
        String counterpart, String see) {

    public MigrationFinding {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(what, "what");
        Objects.requireNonNull(counterpart, "counterpart");
        Objects.requireNonNull(see, "see");
        if (line < 0) {
            throw new IllegalArgumentException("line is negative: " + line);
        }
    }
}
