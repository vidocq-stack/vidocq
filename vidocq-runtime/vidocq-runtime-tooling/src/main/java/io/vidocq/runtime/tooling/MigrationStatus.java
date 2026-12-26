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
import java.util.stream.Collectors;

/**
 * How a feature of another runtime moves to Vidocq, in the words of the migration guides (Vidocq/vidocq#1402).
 */
public enum MigrationStatus {
    /** The concept moves with a mechanical change of names. */
    SAME("Same"),
    /** The code or the configuration changes shape. */
    CHANGE("Change"),
    /** Vidocq has no equivalent today. */
    NONE_YET("None yet");

    private final String label;

    MigrationStatus(String label) {
        this.label = label;
    }

    /** The word the guides print in the Status column: {@code Same}, {@code Change} or {@code None yet}. */
    public String label() {
        return label;
    }

    /** The status a guide prints, as the word of its Status column. */
    public static MigrationStatus ofLabel(String label) {
        for (MigrationStatus status : values()) {
            if (status.label.equals(label)) {
                return status;
            }
        }
        throw new IllegalArgumentException("unknown status '" + label + "' (" + labels(true) + ")");
    }

    static MigrationStatus ofName(String name) {
        for (MigrationStatus status : values()) {
            if (status.name().equals(name)) {
                return status;
            }
        }
        throw new IllegalArgumentException("unknown status '" + name + "' (" + labels(false) + ")");
    }

    private static String labels(boolean guideWords) {
        return Arrays.stream(values()).map(s -> guideWords ? s.label : s.name()).collect(Collectors.joining(", "));
    }
}
