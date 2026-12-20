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

import java.util.List;

/**
 * What it takes to drop every object of a schema, which no SQL standard says: per database, as the product name
 * the JDBC driver reports.
 */
final class SchemaCleaner {

    private SchemaCleaner() {}

    /**
     * The statements that empty the schema of a connection and its history table.
     *
     * @param product       {@code DatabaseMetaData.getDatabaseProductName()}
     * @param currentSchema the schema the connection works in
     * @param historyTable  the history table, which may live in another schema
     * @return the statements, to run in order; H2 drops everything, PostgreSQL drops and creates the current schema
     * @throws IllegalStateException         for PostgreSQL when there is no current schema
     * @throws UnsupportedOperationException for any other database
     */
    static List<String> statements(String product, String currentSchema, String historyTable) {
        if ("H2".equalsIgnoreCase(product)) {
            return List.of("DROP ALL OBJECTS");
        }
        if ("PostgreSQL".equalsIgnoreCase(product)) {
            if (currentSchema == null) {
                throw new IllegalStateException("vdsmlt cannot clean PostgreSQL: the connection has no current schema"
                        + " to drop");
            }
            String schema = "\"" + currentSchema.replace("\"", "\"\"") + "\"";
            return List.of("DROP SCHEMA " + schema + " CASCADE", "CREATE SCHEMA " + schema,
                    "DROP TABLE IF EXISTS " + historyTable);
        }
        throw new UnsupportedOperationException("vdsmlt cannot clean a schema on " + product
                + ": drop its objects by hand");
    }
}
