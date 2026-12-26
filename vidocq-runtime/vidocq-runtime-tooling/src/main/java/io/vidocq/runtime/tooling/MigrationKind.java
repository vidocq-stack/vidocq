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

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * What a row of the migration mapping table (Vidocq/vidocq#1402) matches in a project being migrated.
 */
public enum MigrationKind {
    /** A row of a guide table: guide text, not machine matchable (a feature such as WebFlux). */
    FEATURE,
    /** The Maven coordinates {@code groupId:artifactId} of a dependency, parent or plugin; {@code *} is a wildcard. */
    DEPENDENCY,
    /** A Java package or class that a source file imports, as a prefix. */
    IMPORT,
    /** The fully qualified name of an annotation. */
    ANNOTATION,
    /** A configuration key; {@code *} is a wildcard. */
    CONFIG,
    /** A file name or a path pattern; {@code *} matches within one name, {@code **} across folders. */
    FILE;

    /** The name of the kind in the data files: {@code feature}, {@code dependency}, and so on. */
    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    static MigrationKind ofLabel(String label) {
        for (MigrationKind kind : values()) {
            if (kind.label().equals(label)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("unknown kind '" + label + "' (" + labels() + ")");
    }

    private static String labels() {
        return Arrays.stream(values()).map(MigrationKind::label).collect(Collectors.joining(", "));
    }
}
