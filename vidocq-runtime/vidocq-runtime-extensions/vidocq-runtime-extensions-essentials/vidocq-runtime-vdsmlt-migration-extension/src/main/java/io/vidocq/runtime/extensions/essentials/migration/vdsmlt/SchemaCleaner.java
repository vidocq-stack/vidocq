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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What it takes to drop every object of one schema, which no SQL standard says: per database, as the product name
 * the JDBC driver reports. Only the schema the connection works in is emptied, and the history table when it lives
 * in a schema of its own: the other schemas of the database, its users and its roles stay.
 */
final class SchemaCleaner {

    /**
     * The objects of an H2 schema, as {@code rank, kind, name}, in the order they are dropped: a domain after the
     * tables whose columns use it. A sequence of an identity column is not listed: it goes with its table. A local
     * temporary table belongs to its session. A materialized view is listed among the views without a definition,
     * and left out: {@link #H2_MATERIALIZED_VIEWS}.
     */
    private static final String H2_OBJECTS = "SELECT 1, 'SYNONYM', SYNONYM_NAME FROM INFORMATION_SCHEMA.SYNONYMS"
            + " WHERE SYNONYM_SCHEMA = ?"
            + " UNION ALL SELECT 2, 'VIEW', TABLE_NAME FROM INFORMATION_SCHEMA.VIEWS"
            + " WHERE TABLE_SCHEMA = ? AND VIEW_DEFINITION IS NOT NULL"
            + " UNION ALL SELECT 3, 'TABLE', TABLE_NAME FROM INFORMATION_SCHEMA.TABLES"
            + " WHERE TABLE_SCHEMA = ? AND TABLE_TYPE IN ('BASE TABLE', 'GLOBAL TEMPORARY')"
            + " UNION ALL SELECT 4, 'SEQUENCE', SEQUENCE_NAME FROM INFORMATION_SCHEMA.SEQUENCES"
            + " WHERE SEQUENCE_SCHEMA = ?"
            + " UNION ALL SELECT 5, 'CONSTANT', CONSTANT_NAME FROM INFORMATION_SCHEMA.CONSTANTS"
            + " WHERE CONSTANT_SCHEMA = ?"
            + " UNION ALL SELECT 6, CASE ROUTINE_TYPE WHEN 'AGGREGATE' THEN 'AGGREGATE' ELSE 'ALIAS' END, ROUTINE_NAME"
            + " FROM INFORMATION_SCHEMA.ROUTINES WHERE ROUTINE_SCHEMA = ?"
            + " UNION ALL SELECT 7, 'DOMAIN', DOMAIN_NAME FROM INFORMATION_SCHEMA.DOMAINS WHERE DOMAIN_SCHEMA = ?"
            + " ORDER BY 1";

    /**
     * The materialized views of an H2 schema, which stop the clean before any drop. H2 2.3 keeps one in a table of
     * its own, which it cannot drop while the view exists, and which stays in the schema, without a name, once the
     * view is dropped: the next {@code CREATE TABLE} there fails.
     */
    private static final String H2_MATERIALIZED_VIEWS = "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.VIEWS"
            + " WHERE TABLE_SCHEMA = ? AND VIEW_DEFINITION IS NULL ORDER BY TABLE_NAME";

    private SchemaCleaner() {}

    /**
     * Empties the schema {@code c} works in, and drops the history table. H2 drops the objects of the schema one by
     * one and keeps the schema, which cannot be dropped when it is {@code PUBLIC}; PostgreSQL drops the schema and
     * creates it again, in the transaction of {@code c}. Commits, or rolls back on the first failure.
     *
     * @param c       the connection, not in auto-commit mode; not closed
     * @param product {@code DatabaseMetaData.getDatabaseProductName()}
     * @param table   the history table, which may live in another schema
     * @throws IllegalStateException         when the connection has no current schema, and on H2 for a schema
     *                                       holding a materialized view, before any drop
     * @throws UnsupportedOperationException for any other database, before any statement
     */
    static void clean(Connection c, String product, HistoryTable table) throws SQLException {
        if ("H2".equalsIgnoreCase(product)) {
            String schema = currentSchema(c.getSchema(), product);
            refuseMaterializedViews(c, schema);
            List<String> statements = new ArrayList<>(h2Drops(c, schema));
            statements.addAll(historyElsewhere(table));
            // H2 commits each DDL statement itself: a failure leaves dropped what was dropped before it
            executeAll(c, statements);
        } else if ("PostgreSQL".equalsIgnoreCase(product)) {
            executeAll(c, postgresql(c.getSchema(), table));
        } else {
            throw new UnsupportedOperationException("vdsmlt cannot clean a schema on " + product
                    + ": drop its objects by hand");
        }
    }

    /**
     * The statements that clean a PostgreSQL schema: drop it, create it again, and drop the history table when its
     * name has a schema. An unqualified history table lived in the dropped schema; a {@code DROP TABLE} of that name
     * would reach a table of another schema of the search path.
     *
     * @param currentSchema the schema the connection works in
     * @param table         the history table
     * @throws IllegalStateException when there is no current schema
     */
    static List<String> postgresql(String currentSchema, HistoryTable table) {
        String schema = quoted(currentSchema(currentSchema, "PostgreSQL"));
        List<String> statements = new ArrayList<>(List.of("DROP SCHEMA " + schema + " CASCADE",
                "CREATE SCHEMA " + schema));
        statements.addAll(historyElsewhere(table));
        return statements;
    }

    /**
     * The drop of a history table named with its schema, as it was created: unquoted. Nothing for an unqualified
     * name, whose table was in the schema just emptied.
     */
    private static List<String> historyElsewhere(HistoryTable table) {
        return table.schema() == null ? List.of() : List.of("DROP TABLE IF EXISTS " + table.name());
    }

    /** One {@code DROP} per object of the H2 schema, each named with its schema. */
    private static List<String> h2Drops(Connection c, String schema) throws SQLException {
        Set<String> drops = new LinkedHashSet<>(); // an overloaded alias is listed once per signature
        try (PreparedStatement statement = c.prepareStatement(H2_OBJECTS)) {
            for (int i = 1; i <= 7; i++) {
                statement.setString(i, schema);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String kind = rows.getString(2);
                    drops.add("DROP " + kind + " IF EXISTS " + quoted(schema) + "." + quoted(rows.getString(3))
                            + (cascades(kind) ? " CASCADE" : ""));
                }
            }
        }
        return List.copyOf(drops);
    }

    private static void refuseMaterializedViews(Connection c, String schema) throws SQLException {
        List<String> views = new ArrayList<>();
        try (PreparedStatement statement = c.prepareStatement(H2_MATERIALIZED_VIEWS)) {
            statement.setString(1, schema);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    views.add(rows.getString(1));
                }
            }
        }
        if (!views.isEmpty()) {
            throw new IllegalStateException("vdsmlt cannot clean H2 schema " + schema + ": it holds the materialized"
                    + " views " + views + ", which H2 cannot drop without leaving their table behind; nothing was"
                    + " dropped");
        }
    }

    /** Whether the drop takes what depends on the object along: a view, a foreign key, a column's domain. */
    private static boolean cascades(String kind) {
        return "TABLE".equals(kind) || "VIEW".equals(kind) || "DOMAIN".equals(kind);
    }

    private static String currentSchema(String schema, String product) {
        if (schema == null) {
            throw new IllegalStateException("vdsmlt cannot clean " + product + ": the connection has no current"
                    + " schema to empty");
        }
        return schema;
    }

    /** A delimited identifier: {@code "} around, each {@code "} inside doubled. */
    private static String quoted(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /** Runs {@code statements} in the transaction of {@code c} and commits, or rolls back on the first failure. */
    private static void executeAll(Connection c, List<String> statements) throws SQLException {
        try {
            for (String sql : statements) {
                try (Statement statement = c.createStatement()) {
                    statement.execute(sql);
                }
            }
            c.commit();
        } catch (SQLException e) {
            try {
                c.rollback();
            } catch (SQLException rollbackFailed) {
                e.addSuppressed(rollbackFailed);
            }
            throw e;
        }
    }
}
