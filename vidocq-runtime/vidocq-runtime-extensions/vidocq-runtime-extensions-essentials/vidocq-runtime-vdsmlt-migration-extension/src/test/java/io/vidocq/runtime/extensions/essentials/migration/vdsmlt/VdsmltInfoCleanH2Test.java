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

import io.vidocq.runtime.extensions.essentials.migration.MigrationInfo;
import io.vidocq.runtime.extensions.essentials.migration.MigrationInfo.Migration;
import io.vidocq.runtime.extensions.essentials.migration.MigrationResult;
import io.vidocq.runtime.extensions.essentials.migration.MigrationTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code info} and {@code clean} of {@link VdsmltSchemaMigrator} on an in-memory H2 database. */
class VdsmltInfoCleanH2Test {

    private static final String TABLE = "vdsmlt_schema_history";

    private final Scripts scripts = new Scripts()
            .put("V2__seed.sql", "INSERT INTO item (id) VALUES (1);")
            .put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
    private final String url = "jdbc:h2:mem:vdsmlt-info-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=50";

    @Test
    void infoBeforeAnyRunListsEveryScriptAsPendingAndCreatesNothing() throws Exception {
        MigrationInfo info = info(target(false));

        assertEquals(List.of(), info.applied());
        assertEquals(List.of(new Migration("1", "create", "SQL", "", "Pending"),
                new Migration("2", "seed", "SQL", "", "Pending")), info.pending());
        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_name = '"
                + TABLE.toUpperCase(Locale.ROOT) + "'"), "listing writes nothing");
    }

    @Test
    void infoAfterARunListsTheHistoryAndNothingPending() {
        migrate(target(false));

        MigrationInfo info = info(target(false));

        assertEquals(List.of(), info.pending());
        assertEquals(List.of("1", "2"), info.applied().stream().map(Migration::version).toList());
        Migration first = info.applied().getFirst();
        assertEquals("create", first.description());
        assertEquals("SQL", first.type());
        assertEquals("Success", first.state());
        assertFalse(first.installedOn().isEmpty());
        assertNotNull(Instant.parse(first.installedOn()), "ISO-8601: " + first.installedOn());
    }

    @Test
    void infoListsAScriptAddedLaterAsPending() {
        migrate(target(false));
        scripts.put("V10__later.sql", "SELECT 1;").put("V3__third.sql", "SELECT 1;");

        MigrationInfo info = info(target(false));

        assertEquals(List.of("3", "10"), info.pending().stream().map(Migration::version).toList());
        assertEquals(2, info.applied().size());
    }

    @Test
    void infoShowsAFailedScriptAsFailedAndNoLongerAsPending() {
        scripts.put("V2__seed.sql", "INSERT INTO nowhere (id) VALUES (1);");
        MigrationTarget target = target(false);
        assertThrows(IllegalStateException.class, () -> migrate(target));

        MigrationInfo info = info(target(false));

        assertEquals(List.of("Success", "Failed"), info.applied().stream().map(Migration::state).toList());
        assertEquals(List.of(), info.pending());
    }

    @Test
    void infoTakesNoLock() throws Exception {
        migrate(target(false));
        HistoryTable table = new HistoryTable(null);
        try (Connection holder = DriverManager.getConnection(url, "sa", "")) {
            holder.setAutoCommit(false);
            table.lock(holder);

            assertEquals(2, info(target(false)).applied().size());

            holder.rollback();
        }
    }

    @Test
    void infoOfAHistoryTableInASchemaReadsThatTable() {
        MigrationTarget target = new MigrationTarget("default", url, "sa", "", List.of(), false, false, "app.history");
        migrate(target);

        assertEquals(2, info(target).applied().size());
        assertEquals(0, info(target(false)).applied().size(), "the default table is another one");
    }

    @Test
    void cleanIsRefusedWhileItIsDisabledAndDropsNothing() throws Exception {
        MigrationTarget target = target(true);
        migrate(target);
        VdsmltSchemaMigrator migrator = new VdsmltSchemaMigrator();
        ClassLoader loader = scripts.loader();

        var e = assertThrows(IllegalStateException.class, () -> migrator.clean(target, loader));

        assertTrue(e.getMessage().contains("clean is disabled for datasource default"), e.getMessage());
        assertEquals(1, count("SELECT COUNT(*) FROM item WHERE id = 1"));
    }

    @Test
    void cleanDropsEveryObjectAndTheNextRunAppliesEveryScriptAgain() throws Exception {
        migrate(target(false));

        new VdsmltSchemaMigrator().clean(target(false), scripts.loader());

        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'PUBLIC'"));
        assertEquals(new MigrationResult(2, "2", false), migrate(target(false)));
        assertEquals(1, count("SELECT COUNT(*) FROM item"));
    }

    /** The clean empties the datasource's schema: another schema of the database, and its users, stay. */
    @Test
    void cleanLeavesTheOtherSchemasAndTheUsersOfTheDatabaseAlone() throws Exception {
        migrate(target(false));
        execute("CREATE SCHEMA other", "CREATE TABLE other.keep (id INT)", "INSERT INTO other.keep VALUES (7)",
                "CREATE USER keeper PASSWORD 'keeper'");

        new VdsmltSchemaMigrator().clean(target(false), scripts.loader());

        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'PUBLIC'"));
        assertEquals(1, count("SELECT COUNT(*) FROM other.keep WHERE id = 7"), "the other schema keeps its rows");
        assertEquals(1, count("SELECT COUNT(*) FROM information_schema.users WHERE user_name = 'KEEPER'"));
        assertEquals(new MigrationResult(2, "2", false), migrate(target(false)));
    }

    /** A datasource whose schema is not {@code PUBLIC}: that schema is emptied and kept, {@code PUBLIC} stays. */
    @Test
    void cleanOfADatasourceInAnotherSchemaEmptiesThatSchemaOnly() throws Exception {
        execute("CREATE SCHEMA app", "CREATE TABLE public.keep (id INT)", "INSERT INTO public.keep VALUES (7)");
        MigrationTarget app = new MigrationTarget("default", url + ";SCHEMA=APP", "sa", "", List.of(), false, false);
        migrate(app);
        assertEquals(2, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'APP'"));

        new VdsmltSchemaMigrator().clean(app, scripts.loader());

        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'APP'"));
        assertEquals(1, count("SELECT COUNT(*) FROM public.keep WHERE id = 7"), "PUBLIC keeps its rows");
        assertEquals(new MigrationResult(2, "2", false), migrate(app), "the schema is still there to migrate");
    }

    /** What {@code DROP ALL OBJECTS} dropped in the schema, the clean still drops, one object after the other. */
    @Test
    void cleanDropsEveryKindOfObjectOfTheSchema() throws Exception {
        migrate(target(false));
        execute("CREATE TABLE parent (id INT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY)",
                "CREATE TABLE child (id INT PRIMARY KEY, parent_id INT REFERENCES parent (id))",
                "CREATE VIEW parents AS SELECT * FROM parent", "CREATE VIEW parents_again AS SELECT * FROM parents",
                "CREATE SEQUENCE numbers", "CREATE CONSTANT answer VALUE 42",
                "CREATE DOMAIN positive AS INT CHECK (VALUE > 0)", "CREATE DOMAIN small AS positive",
                "CREATE TABLE sized (size small)", "CREATE ALIAS absolute FOR \"java.lang.Math.abs(int)\"",
                "CREATE SYNONYM elder FOR parent", "CREATE GLOBAL TEMPORARY TABLE scratch (id INT)");

        new VdsmltSchemaMigrator().clean(target(false), scripts.loader());

        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'PUBLIC'"));
        for (String kind : List.of("sequence", "constant", "domain", "routine", "synonym")) {
            assertEquals(0, count("SELECT COUNT(*) FROM information_schema." + kind + "s WHERE " + kind
                    + "_schema = 'PUBLIC'"), kind);
        }
        assertEquals(new MigrationResult(2, "2", false), migrate(target(false)));
    }

    /**
     * H2 2.3 drops a materialized view and leaves its table in the schema, nameless, where the next {@code CREATE
     * TABLE} fails: the clean refuses before any drop. In a thread of its own, as {@code DROP ALL OBJECTS} never
     * returned there.
     */
    @Test
    @Timeout(value = 60, threadMode = ThreadMode.SEPARATE_THREAD)
    void cleanOfASchemaHoldingAMaterializedViewIsRefusedAndDropsNothing() throws Exception {
        migrate(target(false));
        execute("CREATE MATERIALIZED VIEW items_frozen AS SELECT * FROM item");
        VdsmltSchemaMigrator migrator = new VdsmltSchemaMigrator();
        MigrationTarget target = target(false);
        ClassLoader loader = scripts.loader();

        var e = assertThrows(IllegalStateException.class, () -> migrator.clean(target, loader));

        assertTrue(e.getMessage().contains("ITEMS_FROZEN"), e.getMessage());
        assertEquals(1, count("SELECT COUNT(*) FROM item WHERE id = 1"), "nothing was dropped");
    }

    /** A history table in a schema of its own is dropped; the other tables of that schema stay. */
    @Test
    void cleanDropsAHistoryTableKeptInAnotherSchemaAndNothingElseThere() throws Exception {
        MigrationTarget target = new MigrationTarget("default", url, "sa", "", List.of(), false, false, "app.history");
        migrate(target);
        execute("CREATE TABLE app.keep (id INT)", "INSERT INTO app.keep VALUES (7)");

        new VdsmltSchemaMigrator().clean(target, scripts.loader());

        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'APP'"
                + " AND table_name = 'HISTORY'"));
        assertEquals(1, count("SELECT COUNT(*) FROM app.keep WHERE id = 7"));
        assertEquals(new MigrationResult(2, "2", false), migrate(target));
    }

    @Test
    void cleanOfPostgresqlDropsAndCreatesTheCurrentSchemaAndAHistoryTableOfAnotherSchema() {
        assertEquals(List.of("DROP SCHEMA \"pub\"\"lic\" CASCADE", "CREATE SCHEMA \"pub\"\"lic\"",
                "DROP TABLE IF EXISTS app.history"),
                SchemaCleaner.postgresql("pub\"lic", new HistoryTable("app.history")));
    }

    /** An unqualified history table was in the dropped schema: a drop by that name would reach another schema. */
    @Test
    void cleanOfPostgresqlDropsNoUnqualifiedTable() {
        assertEquals(List.of("DROP SCHEMA \"app\" CASCADE", "CREATE SCHEMA \"app\""),
                SchemaCleaner.postgresql("app", new HistoryTable(null)));
    }

    @Test
    void cleanOfPostgresqlWithoutACurrentSchemaIsRefusedNotANullPointer() {
        HistoryTable table = new HistoryTable(TABLE);

        var e = assertThrows(IllegalStateException.class, () -> SchemaCleaner.postgresql(null, table));

        assertTrue(e.getMessage().contains("current schema"), e.getMessage());
    }

    @Test
    void cleanOfAnotherDatabaseIsNotSupportedAndSendsNothing() {
        HistoryTable table = new HistoryTable(TABLE);

        var e = assertThrows(UnsupportedOperationException.class, () -> SchemaCleaner.clean(null, "MySQL", table));

        assertTrue(e.getMessage().contains("MySQL"), e.getMessage());
    }

    /** The public migrator takes any target: the name it writes into SQL is checked again here. */
    @Test
    void aHistoryTableNameThatIsNoIdentifierIsRefusedBeforeAnySql() {
        MigrationTarget target = new MigrationTarget("default", url, "sa", "", List.of(), false, false,
                "history; DROP TABLE item");

        VdsmltSchemaMigrator migrator = new VdsmltSchemaMigrator();
        var lister = scripts.lister();
        var loader = scripts.loader();

        var migrate = assertThrows(IllegalArgumentException.class, () -> migrator.migrate(target, lister, loader));
        var info = assertThrows(IllegalArgumentException.class, () -> migrator.info(target, lister, loader));
        var clean = assertThrows(IllegalArgumentException.class, () -> migrator.clean(target, loader));

        assertTrue(migrate.getMessage().contains("history; DROP TABLE item"), migrate.getMessage());
        assertTrue(info.getMessage().contains("not a table name"), info.getMessage());
        assertTrue(clean.getMessage().contains("not a table name"), clean.getMessage());
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private MigrationTarget target(boolean cleanDisabled) {
        return new MigrationTarget("default", url, "sa", "", List.of(), false, cleanDisabled);
    }

    private MigrationResult migrate(MigrationTarget target) {
        return new VdsmltSchemaMigrator().migrate(target, scripts.lister(), scripts.loader());
    }

    private MigrationInfo info(MigrationTarget target) {
        return new VdsmltSchemaMigrator().info(target, scripts.lister(), scripts.loader());
    }

    private void execute(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement()) {
            for (String sql : statements) {
                s.execute(sql);
            }
        }
    }

    private int count(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
