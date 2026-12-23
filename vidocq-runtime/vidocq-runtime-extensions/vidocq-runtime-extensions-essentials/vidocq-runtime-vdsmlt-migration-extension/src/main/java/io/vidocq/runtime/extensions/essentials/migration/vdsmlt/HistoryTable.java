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

import io.vidocq.runtime.extensions.essentials.migration.MigrationTarget;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The history table of one datasource: what it holds, and the few statements that read and write it. The name is
 * used unquoted, as the migration extension checked it ({@code [schema.]table}); the row of rank 0 is the lock row,
 * never listed, counted or validated by the callers.
 *
 * <p>Every method takes the connection to work on; none of them closes it. A method that writes commits only where
 * it says so.
 */
final class HistoryTable {

    /** The table of a datasource whose {@code vidocq.migration[.<name>].table} is not set. */
    static final String DEFAULT_NAME = "vdsmlt_schema_history";

    /** The rank of the lock row. */
    static final int LOCK_RANK = 0;

    private static final String LOCK_DESCRIPTION = "<< VDSMLT lock >>";
    private static final String LOCK_SCRIPT = "<lock>";

    /**
     * One row of the history.
     *
     * @param rank        {@code installed_rank}: 1, 2, 3, ... in the order applied
     * @param version     the version, as recorded
     * @param description what the script does
     * @param script      the script's path relative to its location
     * @param checksum    the checksum of the script when it ran; empty when not known yet
     * @param installedOn when it ran
     * @param success     {@code false} for a script that failed
     */
    record Row(int rank, String version, String description, String script, String checksum,
               Timestamp installedOn, boolean success) {}

    private final String name;
    private final String schema;
    private final String table;

    /**
     * @param name the table, {@code table} or {@code schema.table}; {@code null} for {@link #DEFAULT_NAME}
     * @throws IllegalArgumentException when it is no such name: it is written into SQL unquoted, and the migrator
     *                                  takes any target, not only one the migration extension built
     */
    HistoryTable(String name) {
        if (name != null && !MigrationTarget.isHistoryTableName(name)) {
            throw new IllegalArgumentException("vdsmlt: '" + name + "' is not a table name: use letters, digits and"
                    + " underscores, not starting with a digit, optionally prefixed by a schema and a dot, such as"
                    + " app.schema_history");
        }
        this.name = name == null ? DEFAULT_NAME : name;
        int dot = this.name.indexOf('.');
        this.schema = dot < 0 ? null : this.name.substring(0, dot);
        this.table = dot < 0 ? this.name : this.name.substring(dot + 1);
    }

    /** The name as configured, such as {@code app.history}. */
    String name() {
        return name;
    }

    /** The schema the name gives, such as {@code app}; {@code null} for a name without one. */
    String schema() {
        return schema;
    }

    /**
     * Whether the table exists. The database says how it stores identifiers, so the name is tried as given, in upper
     * case and in lower case; a table of the current schema when the name has none.
     */
    boolean exists(Connection c) throws SQLException {
        DatabaseMetaData metaData = c.getMetaData();
        String escape = metaData.getSearchStringEscape();
        Set<String> schemas = new LinkedHashSet<>();
        if (schema != null) {
            schemas.addAll(cases(schema));
        } else {
            String current = c.getSchema();
            schemas.add(current);
        }
        for (String candidateSchema : schemas) {
            for (String candidate : cases(table)) {
                try (ResultSet tables = metaData.getTables(null,
                        candidateSchema == null ? null : escaped(candidateSchema, escape),
                        escaped(candidate, escape), new String[]{"TABLE"})) {
                    if (tables.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Creates the table, its schema when the name has one, and the lock row, each when absent, and commits. A
     * second instance doing the same at once loses on the first {@code CREATE}: it checks that the table exists now
     * and goes on. The connection must not be in auto-commit mode.
     */
    void create(Connection c) throws SQLException {
        if (schema != null && !schemaExists(c)) {
            createOrFindAgain(c, "CREATE SCHEMA " + schema, () -> schemaExists(c));
        }
        if (!exists(c)) {
            createOrFindAgain(c, "CREATE TABLE " + name + " ("
                    + "installed_rank INT NOT NULL PRIMARY KEY, "
                    + "version VARCHAR(" + Script.MAX_VERSION + ") NOT NULL, "
                    + "description VARCHAR(" + Script.MAX_DESCRIPTION + ") NOT NULL, "
                    + "script VARCHAR(" + Script.MAX_PATH + ") NOT NULL, "
                    + "checksum VARCHAR(64) NOT NULL, "
                    + "installed_by VARCHAR(100) NOT NULL, "
                    + "installed_on TIMESTAMP NOT NULL, "
                    + "execution_time INT NOT NULL, "
                    + "success SMALLINT NOT NULL)", () -> exists(c));
        }
        if (!hasLockRow(c)) {
            try {
                insert(c, new Entry(LOCK_RANK, "0", LOCK_DESCRIPTION, LOCK_SCRIPT, "", 0, true));
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                if (!hasLockRow(c)) {
                    throw e;
                }
            }
        }
        c.commit();
    }

    /** Takes the lock: a write to the lock row, which a second instance blocks on until this transaction ends. */
    void lock(Connection c) throws SQLException {
        try (Statement statement = c.createStatement()) {
            if (statement.executeUpdate("UPDATE " + name + " SET installed_by = installed_by WHERE installed_rank = " // NOSONAR java:S2077 - name is a final identifier checked by the constructor
                    + LOCK_RANK) != 1) {
                throw new SQLException("the lock row of " + name + " is missing");
            }
        }
    }

    /** The rows by rank, the lock row left out. */
    List<Row> rows(Connection c) throws SQLException {
        List<Row> rows = new ArrayList<>();
        try (Statement statement = c.createStatement();
             ResultSet rs = statement.executeQuery("SELECT installed_rank, version, description, script, checksum," // NOSONAR java:S2077 - name is a final identifier checked by the constructor
                     + " installed_on, success FROM " + name + " WHERE installed_rank > " + LOCK_RANK
                     + " ORDER BY installed_rank")) {
            while (rs.next()) {
                rows.add(new Row(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getTimestamp(6), rs.getInt(7) == 1));
            }
        }
        return rows;
    }

    /** Records {@code script} as run, or as failed. Does not commit. */
    void write(Connection c, int rank, Script script, long millis, boolean success) throws SQLException {
        insert(c, new Entry(rank, script.version(), script.description(), script.path(), script.checksum(), millis,
                success));
    }

    /** One row to insert. */
    private record Entry(int rank, String version, String description, String script, String checksum, long millis,
                         boolean success) {}

    /** Writes the checksum of a row that had none. Does not commit. */
    void setChecksum(Connection c, int rank, String checksum) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("UPDATE " + name // NOSONAR java:S2077 - name is a final identifier checked by the constructor
                + " SET checksum = ? WHERE installed_rank = ?")) {
            statement.setString(1, checksum);
            statement.setInt(2, rank);
            statement.executeUpdate();
        }
    }

    private void insert(Connection c, Entry entry) throws SQLException {
        String user = c.getMetaData().getUserName();
        try (PreparedStatement statement = c.prepareStatement("INSERT INTO " + name + " (installed_rank, version," // NOSONAR java:S2077 - name is a final identifier checked by the constructor
                + " description, script, checksum, installed_by, installed_on, execution_time, success)"
                + " VALUES (?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, ?, ?)")) {
            statement.setInt(1, entry.rank());
            statement.setString(2, entry.version());
            statement.setString(3, entry.description());
            statement.setString(4, entry.script());
            statement.setString(5, entry.checksum());
            statement.setString(6, user == null ? "" : user.substring(0, Math.min(user.length(), 100)));
            statement.setInt(7, (int) Math.min(entry.millis(), Integer.MAX_VALUE));
            statement.setInt(8, entry.success() ? 1 : 0);
            statement.executeUpdate();
        }
    }

    private boolean hasLockRow(Connection c) throws SQLException {
        try (Statement statement = c.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM " + name + " WHERE installed_rank = " // NOSONAR java:S2077 - name is a final identifier checked by the constructor
                     + LOCK_RANK)) {
            return rs.next() && rs.getInt(1) > 0;
        }
    }

    private boolean schemaExists(Connection c) throws SQLException {
        DatabaseMetaData metaData = c.getMetaData();
        String escape = metaData.getSearchStringEscape();
        for (String candidate : cases(schema)) {
            try (ResultSet schemas = metaData.getSchemas(null, escaped(candidate, escape))) {
                if (schemas.next()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Runs a {@code CREATE}, commits; when it fails, an instance that was faster has created it: look again. */
    private static void createOrFindAgain(Connection c, String sql, Existence exists) throws SQLException {
        try (Statement statement = c.createStatement()) {
            statement.execute(sql);
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            if (!exists.check()) {
                throw e;
            }
        }
    }

    @FunctionalInterface
    private interface Existence {
        boolean check() throws SQLException;
    }

    /** The name as given, in upper case and in lower case, each once. */
    private static Set<String> cases(String identifier) {
        Set<String> cases = new LinkedHashSet<>();
        cases.add(identifier);
        cases.add(identifier.toUpperCase(Locale.ROOT));
        cases.add(identifier.toLowerCase(Locale.ROOT));
        return cases;
    }

    /** A name as a {@code LIKE} pattern of the metadata calls, where {@code _} and {@code %} are wildcards. */
    private static String escaped(String name, String escape) {
        if (escape == null || escape.isEmpty()) {
            return name;
        }
        return name.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }
}
