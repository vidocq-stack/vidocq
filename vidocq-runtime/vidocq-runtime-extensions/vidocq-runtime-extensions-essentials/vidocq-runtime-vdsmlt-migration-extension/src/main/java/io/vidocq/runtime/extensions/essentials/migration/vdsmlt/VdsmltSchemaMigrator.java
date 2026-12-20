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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import io.vidocq.runtime.extensions.essentials.migration.MigrationResult;
import io.vidocq.runtime.extensions.essentials.migration.MigrationTarget;
import io.vidocq.runtime.extensions.essentials.migration.SchemaMigrator;

import java.util.List;

/**
 * VDSMLT, the Vidocq light schema migration tool: a {@link SchemaMigrator} that applies versioned SQL scripts with
 * nothing but {@code java.sql}.
 */
public final class VdsmltSchemaMigrator implements SchemaMigrator {

    private static final String DEFAULT_LOCATION = "classpath:db/migration";

    @Override
    public String engine() {
        return "vdsmlt";
    }

    @Override
    public List<String> defaultLocations() {
        return List.of(DEFAULT_LOCATION);
    }

    @Override
    public MigrationResult migrate(MigrationTarget target) {
        throw new UnsupportedOperationException("vdsmlt cannot migrate yet");
    }
}
