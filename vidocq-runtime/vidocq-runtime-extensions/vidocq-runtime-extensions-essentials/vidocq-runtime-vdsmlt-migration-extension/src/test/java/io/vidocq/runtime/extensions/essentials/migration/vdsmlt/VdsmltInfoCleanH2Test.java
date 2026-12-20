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

    @Test
    void cleanOfAnH2DatabaseDropsEverythingInOneStatement() {
        assertEquals(List.of("DROP ALL OBJECTS"), SchemaCleaner.statements("H2", "PUBLIC", TABLE));
    }

    @Test
    void cleanOfPostgresqlDropsAndCreatesTheCurrentSchemaAndTheHistoryTable() {
        assertEquals(List.of("DROP SCHEMA \"pub\"\"lic\" CASCADE", "CREATE SCHEMA \"pub\"\"lic\"",
                "DROP TABLE IF EXISTS app.history"), SchemaCleaner.statements("PostgreSQL", "pub\"lic", "app.history"));
    }

    @Test
    void cleanOfPostgresqlWithoutACurrentSchemaIsRefusedNotANullPointer() {
        var e = assertThrows(IllegalStateException.class, () -> SchemaCleaner.statements("PostgreSQL", null, TABLE));

        assertTrue(e.getMessage().contains("current schema"), e.getMessage());
    }

    @Test
    void cleanOfAnotherDatabaseIsNotSupported() {
        var e = assertThrows(UnsupportedOperationException.class,
                () -> SchemaCleaner.statements("MySQL", "app", TABLE));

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

    private int count(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
