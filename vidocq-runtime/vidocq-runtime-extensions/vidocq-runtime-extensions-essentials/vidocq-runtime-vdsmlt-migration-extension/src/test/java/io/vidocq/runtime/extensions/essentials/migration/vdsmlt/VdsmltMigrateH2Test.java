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
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A run of {@link VdsmltSchemaMigrator#migrate} on an in-memory H2 database. */
class VdsmltMigrateH2Test {

    private static final String TABLE = "vdsmlt_schema_history";

    private final Scripts scripts = new Scripts();
    private final String url = url();

    @Test
    void aFirstRunAppliesEveryScriptInVersionOrder() throws Exception {
        scripts.put("V2__seed.sql", "INSERT INTO item (id) VALUES (1);")
                .put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");

        MigrationResult result = migrate(target(url));

        assertEquals(new MigrationResult(2, "2", false), result);
        assertEquals(1, scalar(url, "SELECT COUNT(*) FROM item"));
        assertEquals(List.of("1 create SUCCESS", "2 seed SUCCESS"), history(url));
    }

    @Test
    void theHistoryRecordsWhoWhenHowLongAndAChecksum() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(target(url));

        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery("SELECT installed_rank, version, description, script, checksum, installed_by,"
                     + " installed_on, execution_time, success FROM " + TABLE + " WHERE installed_rank > 0")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt("installed_rank"));
            assertEquals("1", rs.getString("version"));
            assertEquals("create", rs.getString("description"));
            assertEquals("V1__create.sql", rs.getString("script"));
            assertEquals(scripts.script("V1__create.sql").checksum(), rs.getString("checksum"));
            assertEquals("SA", rs.getString("installed_by"));
            assertTrue(rs.getTimestamp("installed_on") != null);
            assertTrue(rs.getInt("execution_time") >= 0);
            assertEquals(1, rs.getInt("success"));
            assertFalse(rs.next());
        }
    }

    @Test
    void aSecondRunAppliesNothingAndKeepsTheVersion() {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__seed.sql", "INSERT INTO item (id) VALUES (1);");
        migrate(target(url));

        assertEquals(new MigrationResult(0, "2", false), migrate(target(url)));
    }

    @Test
    void aNewScriptIsTheOnlyOneApplied() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__seed.sql", "INSERT INTO item (id) VALUES (1);");
        migrate(target(url));
        scripts.put("V3__more.sql", "INSERT INTO item (id) VALUES (2);");

        assertEquals(new MigrationResult(1, "3", false), migrate(target(url)));
        assertEquals(2, scalar(url, "SELECT COUNT(*) FROM item"));
    }

    @Test
    void severalStatementsOfAScriptRunInOneTransaction() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY, name VARCHAR(20));\n"
                + "INSERT INTO item VALUES (1, 'a;b');\n-- a comment; with a semicolon\n"
                + "INSERT INTO item VALUES (2, 'c');");

        migrate(target(url));

        assertEquals(2, scalar(url, "SELECT COUNT(*) FROM item"));
        assertEquals(1, scalar(url, "SELECT COUNT(*) FROM item WHERE name = 'a;b'"));
    }

    @Test
    void noScriptAndNoHistoryIsNothingFound() {
        assertEquals(new MigrationResult(0, "(none)", true), migrate(target(url)));
    }

    @Test
    void noScriptButAHistoryRefusesBecauseTheAppliedScriptsAreGone() {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(target(url));
        scripts.remove("V1__create.sql");

        var e = assertThrows(IllegalStateException.class, () -> migrate(target(url)));

        assertTrue(e.getMessage().contains("V1 is applied but no script has that version any more"), e.getMessage());
        assertNamesDatasourceAndTable(e);
    }

    @Test
    void aChangedAppliedScriptIsRefusedWithTheStatementThatAcceptsIt() {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(target(url));
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY, price INT);");

        var e = assertThrows(IllegalStateException.class, () -> migrate(target(url)));

        assertTrue(e.getMessage().contains("V1 (V1__create.sql) was changed after it was applied"), e.getMessage());
        assertTrue(e.getMessage().contains("UPDATE " + TABLE + " SET checksum = '"
                + scripts.script("V1__create.sql").checksum() + "' WHERE installed_rank = 1"), e.getMessage());
        assertNamesDatasourceAndTable(e);
    }

    @Test
    void theRefusedChecksumUpdateIsAcceptedByTheNextRun() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(target(url));
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY, price INT);");
        execute(url, "UPDATE " + TABLE + " SET checksum = '" + scripts.script("V1__create.sql").checksum()
                + "' WHERE installed_rank = 1");

        assertEquals(new MigrationResult(0, "1", false), migrate(target(url)));
    }

    @Test
    void aScriptOlderThanTheLatestAppliedVersionIsRefused() {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__seed.sql", "INSERT INTO item (id) VALUES (1);");
        migrate(target(url));
        scripts.put("V1_5__late.sql", "INSERT INTO item (id) VALUES (2);");

        var e = assertThrows(IllegalStateException.class, () -> migrate(target(url)));

        assertTrue(e.getMessage().contains("V1.5 is older than the latest applied version V2: give it a later"
                + " version"), e.getMessage());
        assertNamesDatasourceAndTable(e);
    }

    @Test
    void aFailingScriptLeavesAFailureRowAndTheNextStartStops() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__broken.sql", "INSERT INTO item (id) VALUES (1);\nINSERT INTO nowhere (id) VALUES (2);");

        var failure = assertThrows(IllegalStateException.class, () -> migrate(target(url)));

        assertTrue(failure.getMessage().contains("V2__broken.sql"), failure.getMessage());
        assertTrue(failure.getMessage().contains("statement 2"), failure.getMessage());
        assertTrue(failure.getMessage().contains("INSERT INTO nowhere (id) VALUES (2)"), failure.getMessage());
        assertTrue(failure.getMessage().toLowerCase().contains("nowhere"), "the driver's own message: "
                + failure.getMessage());
        assertEquals(List.of("1 create SUCCESS", "2 broken FAILED"), history(url));
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM item"), "the statement before the failure is rolled back");

        var next = assertThrows(IllegalStateException.class, () -> migrate(target(url)));

        assertTrue(next.getMessage().contains("V2 failed on "), next.getMessage());
        assertTrue(next.getMessage().contains("Fix the schema by hand, delete its row (installed_rank = 2) from "
                + TABLE + ", then start again"), next.getMessage());
        assertNamesDatasourceAndTable(next);
    }

    @Test
    void afterTheFailureRowIsDeletedTheFixedScriptRuns() throws Exception {
        scripts.put("V1__broken.sql", "CREATE TABLE item (id INT PRIMARY KEY);\nINSERT INTO nowhere (id) VALUES (2);");
        assertThrows(IllegalStateException.class, () -> migrate(target(url)));
        execute(url, "DROP TABLE item");
        execute(url, "DELETE FROM " + TABLE + " WHERE installed_rank = 1");
        scripts.put("V1__broken.sql", "CREATE TABLE item (id INT PRIMARY KEY);");

        assertEquals(new MigrationResult(1, "1", false), migrate(target(url)));
    }

    @Test
    void aHistoryTableInASchemaCreatesTheSchema() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");

        MigrationResult result = migrate(new MigrationTarget("default", url, "sa", "", List.of(), false, true,
                "app.history"));

        assertEquals(1, result.applied());
        assertEquals(1, scalar(url, "SELECT COUNT(*) FROM app.history WHERE installed_rank > 0"));
        assertEquals(1, scalar(url, "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'HISTORY'"
                + " AND table_schema = 'APP'"));
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = '"
                + TABLE.toUpperCase() + "'"));
    }

    @Test
    void aSecondRunOnAHistoryTableInASchemaFindsItAgain() {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        MigrationTarget target = new MigrationTarget("default", url, "sa", "", List.of(), false, true, "app.history");
        migrate(target);

        assertEquals(new MigrationResult(0, "1", false), migrate(target));
    }

    @Test
    void aRowWithAnEmptyChecksumIsFilledInAndNeverRefused() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(target(url));
        execute(url, "UPDATE " + TABLE + " SET checksum = '' WHERE installed_rank = 1");

        assertEquals(new MigrationResult(0, "1", false), migrate(target(url)));

        assertEquals(scripts.script("V1__create.sql").checksum(),
                text(url, "SELECT checksum FROM " + TABLE + " WHERE installed_rank = 1"));
    }

    @Test
    void aVersionWrittenWithAnUnderscoreIsRecordedWithADotAndMatchedAgain() {
        scripts.put("V1_1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(target(url));

        assertEquals(new MigrationResult(0, "1.1", false), migrate(target(url)));
    }

    @Test
    void aLockOtherInstancesHoldIsWaitedForThenGivenUpOn() throws Exception {
        String locked = "jdbc:h2:mem:locked-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=50";
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        HistoryTable table = new HistoryTable(TABLE);
        try (Connection holder = DriverManager.getConnection(locked, "sa", "")) {
            holder.setAutoCommit(false);
            table.create(holder);
            table.lock(holder);

            var e = assertThrows(IllegalStateException.class, () -> new VdsmltSchemaMigrator(Duration.ofMillis(20),
                    Duration.ofMillis(300)).migrate(target(locked), scripts.lister(), scripts.loader()));

            assertTrue(e.getMessage().contains("another instance holds the migration lock of " + TABLE
                    + " on datasource default"), e.getMessage());
            holder.rollback();
        }
        assertEquals(new MigrationResult(1, "1", false), migrate(target(locked)));
    }

    @Test
    void aBadScriptNameStopsTheStartBeforeAnythingIsCreated() throws Exception {
        scripts.put("V1_typo.sql", "CREATE TABLE item (id INT PRIMARY KEY);");

        var e = assertThrows(IllegalArgumentException.class, () -> migrate(target(url)));

        assertTrue(e.getMessage().contains("V1_typo.sql"), e.getMessage());
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = '"
                + TABLE.toUpperCase() + "'"));
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private MigrationResult migrate(MigrationTarget target) {
        return new VdsmltSchemaMigrator().migrate(target, scripts.lister(), scripts.loader());
    }

    private static MigrationTarget target(String url) {
        return new MigrationTarget("default", url, "sa", "", List.of());
    }

    private static void assertNamesDatasourceAndTable(IllegalStateException e) {
        assertTrue(e.getMessage().contains("datasource default"), e.getMessage());
        assertTrue(e.getMessage().contains(TABLE), e.getMessage());
    }

    static String url() {
        return "jdbc:h2:mem:vdsmlt-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    }

    /** {@code <version> <description> SUCCESS|FAILED} of each row but the lock row, by rank. */
    private static List<String> history(String url) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery("SELECT version, description, success FROM " + TABLE
                     + " WHERE installed_rank > 0 ORDER BY installed_rank")) {
            while (rs.next()) {
                rows.add(rs.getString(1) + " " + rs.getString(2) + (rs.getInt(3) == 1 ? " SUCCESS" : " FAILED"));
            }
        }
        return rows;
    }

    private static void execute(String url, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static int scalar(String url, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static String text(String url, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }
}
