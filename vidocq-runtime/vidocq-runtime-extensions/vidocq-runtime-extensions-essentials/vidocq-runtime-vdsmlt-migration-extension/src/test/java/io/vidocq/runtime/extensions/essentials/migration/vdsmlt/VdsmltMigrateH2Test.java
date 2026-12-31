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
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A run of {@link VdsmltSchemaMigrator#migrate} on an in-memory H2 database. */
class VdsmltMigrateH2Test {

    private static final String TABLE = "vdsmlt_schema_history";

    private final Scripts scripts = new Scripts();
    private final String url = url();
    private final MigrationTarget defaultTarget = target(url);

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
            assertNotNull(rs.getTimestamp("installed_on"));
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
        scripts.put("V1__create.sql", """
                CREATE TABLE item (id INT PRIMARY KEY, name VARCHAR(20));
                INSERT INTO item VALUES (1, 'a;b');
                -- a comment; with a semicolon
                INSERT INTO item VALUES (2, 'c');""");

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

        var e = assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));

        assertTrue(e.getMessage().contains("V1 is applied but no script has that version any more"), e.getMessage());
        assertNamesDatasourceAndTable(e);
    }

    @Test
    void aChangedAppliedScriptIsRefusedWithTheStatementThatAcceptsIt() {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(target(url));
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY, price INT);");

        var e = assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));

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

        var e = assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));

        assertTrue(e.getMessage().contains("V1.5 is older than the latest applied version V2: give it a later"
                + " version"), e.getMessage());
        assertNamesDatasourceAndTable(e);
    }

    @Test
    void aFailingScriptLeavesAFailureRowAndTheNextStartStops() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__broken.sql", "INSERT INTO item (id) VALUES (1);\nINSERT INTO nowhere (id) VALUES (2);");

        var failure = assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));

        assertTrue(failure.getMessage().contains("V2__broken.sql"), failure.getMessage());
        assertTrue(failure.getMessage().contains("statement 2"), failure.getMessage());
        assertTrue(failure.getMessage().contains("INSERT INTO nowhere (id) VALUES (2)"), failure.getMessage());
        assertTrue(failure.getMessage().toLowerCase(Locale.ROOT).contains("nowhere"), "the driver's own message: "
                + failure.getMessage());
        assertEquals(List.of("1 create SUCCESS", "2 broken FAILED"), history(url));
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM item"), "the statement before the failure is rolled back");

        var next = assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));

        assertTrue(next.getMessage().contains("V2 failed on "), next.getMessage());
        assertTrue(next.getMessage().contains("Fix the schema by hand, delete its row (installed_rank = 2) from "
                + TABLE + ", then start again"), next.getMessage());
        assertNamesDatasourceAndTable(next);
    }

    @Test
    void afterTheFailureRowIsDeletedTheFixedScriptRuns() throws Exception {
        scripts.put("V1__broken.sql", "CREATE TABLE item (id INT PRIMARY KEY);\nINSERT INTO nowhere (id) VALUES (2);");
        assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));
        assertEquals(List.of("1 broken FAILED"), history(url), "the failure row is there before it is deleted");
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
                + TABLE.toUpperCase(Locale.ROOT) + "'"));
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

    /**
     * The takeover of a database Flyway migrated, with the two statements {@code schema-migration.adoc#vdsmlt-from-flyway}
     * gives, verbatim: keep them equal. Flyway's history on H2 has quoted lower-case names, as Flyway creates it.
     */
    @Test
    void aDatabaseFlywayMigratedIsTakenOverWithTheStatementsOfTheDocumentation() throws Exception {
        execute(url, "CREATE TABLE \"flyway_schema_history\" (\"installed_rank\" INT NOT NULL PRIMARY KEY,"
                + " \"version\" VARCHAR(50), \"description\" VARCHAR(200) NOT NULL, \"type\" VARCHAR(20) NOT NULL,"
                + " \"script\" VARCHAR(1000) NOT NULL, \"checksum\" INT, \"installed_by\" VARCHAR(100) NOT NULL,"
                + " \"installed_on\" TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, \"execution_time\" INT NOT NULL,"
                + " \"success\" BOOLEAN NOT NULL)");
        execute(url, "INSERT INTO \"flyway_schema_history\" (\"installed_rank\", \"version\", \"description\","
                + " \"type\", \"script\", \"checksum\", \"installed_by\", \"execution_time\", \"success\") VALUES"
                + " (1, '1', 'create', 'SQL', 'V1__create.sql', 123, 'SA', 5, TRUE),"
                + " (2, NULL, 'views', 'SQL', 'R__views.sql', 456, 'SA', 1, TRUE)");
        execute(url, "CREATE TABLE item (id INT PRIMARY KEY)");
        execute(url, """
                CREATE TABLE vdsmlt_schema_history (
                    installed_rank INT           NOT NULL PRIMARY KEY,
                    version        VARCHAR(50)   NOT NULL,
                    description    VARCHAR(200)  NOT NULL,
                    script         VARCHAR(1000) NOT NULL,
                    checksum       VARCHAR(64)   NOT NULL,
                    installed_by   VARCHAR(100)  NOT NULL,
                    installed_on   TIMESTAMP     NOT NULL,
                    execution_time INT           NOT NULL,
                    success        SMALLINT      NOT NULL
                )""");
        execute(url, """
                INSERT INTO vdsmlt_schema_history (installed_rank, version, description, script, checksum,
                                                   installed_by, installed_on, execution_time, success)
                SELECT "installed_rank", "version", "description", "script", '',
                       "installed_by", "installed_on", "execution_time", 1
                FROM "flyway_schema_history"
                WHERE "success" AND "type" = 'SQL' AND "version" IS NOT NULL""");
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__seed.sql", "INSERT INTO item (id) VALUES (1);");

        assertEquals(new MigrationResult(1, "2", false), migrate(target(url)));

        assertEquals(List.of("1 create SUCCESS", "2 seed SUCCESS"), history(url));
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

            MigrationTarget lockedTarget = target(locked);
            VdsmltSchemaMigrator impatient = new VdsmltSchemaMigrator(Duration.ofMillis(20), Duration.ofMillis(300));
            var lister = scripts.lister();
            var loader = scripts.loader();

            var e = assertThrows(IllegalStateException.class,
                    () -> impatient.migrate(lockedTarget, lister, loader));

            assertTrue(e.getMessage().contains("another instance holds the migration lock of " + TABLE
                    + " on datasource default"), e.getMessage());
            holder.rollback();
        }
        assertEquals(new MigrationResult(1, "1", false), migrate(target(locked)));
    }

    @Test
    void aBadScriptNameStopsTheStartBeforeAnythingIsCreated() throws Exception {
        scripts.put("V1_typo.sql", "CREATE TABLE item (id INT PRIMARY KEY);");

        var e = assertThrows(IllegalArgumentException.class, () -> migrate(defaultTarget));

        assertTrue(e.getMessage().contains("V1_typo.sql"), e.getMessage());
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = '"
                + TABLE.toUpperCase(Locale.ROOT) + "'"));
    }

    @Test
    void aScriptThatChangesTheSessionSchemaDoesNotRedirectTheHistory() throws Exception {
        scripts.put("V1__elsewhere.sql", "CREATE SCHEMA app;\nSET SCHEMA app;\nCREATE TABLE t (id INT);");

        assertEquals(new MigrationResult(1, "1", false), migrate(target(url)));

        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM app.t"), "the table is in the schema the script chose");
        assertEquals(1, scalar(url, "SELECT COUNT(*) FROM " + TABLE + " WHERE installed_rank > 0"));
        assertEquals(new MigrationResult(0, "1", false), migrate(target(url)), "a second run applies nothing");
    }

    @Test
    void aScriptThatChangesTheSessionSchemaThenFailsLeavesItsFailureRowInTheHistorySchema() throws Exception {
        scripts.put("V1__elsewhere.sql", "CREATE SCHEMA app;\nSET SCHEMA app;\nINSERT INTO nowhere VALUES (1);");

        assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));

        assertEquals(1, scalar(url, "SELECT COUNT(*) FROM " + TABLE + " WHERE success = 0"));
    }

    /** The work connection dies as the failure is recorded: the failure row goes in on a connection of its own. */
    @Test
    void aFailureRowIsWrittenOnAFreshConnectionWhenTheWorkConnectionBreaks() throws Exception {
        scripts.put("V1__broken.sql", "CREATE TABLE item (id INT PRIMARY KEY);\nINSERT INTO nowhere VALUES (1);");
        MigrationTarget target = target(url);
        List<Script> found = ScriptLocations.find(List.of("classpath:db/migration"), false, scripts.lister(),
                scripts.loader());
        MigrationRun run = new MigrationRun(target, new HistoryTable(null), found, scripts.loader(),
                Duration.ofMillis(20), Duration.ofSeconds(5)).withWorkConnection(VdsmltMigrateH2Test::breakingOnRollback);

        var failure = assertThrows(IllegalStateException.class, run::migrate);

        assertTrue(failure.getMessage().contains("V1__broken.sql"), failure.getMessage());
        assertEquals(1, failure.getCause().getSuppressed().length, "the broken connection's own error: "
                + List.of(failure.getCause().getSuppressed()));
        assertEquals(List.of("1 broken FAILED"), history(url));
        var next = assertThrows(IllegalStateException.class, () -> migrate(defaultTarget));
        assertTrue(next.getMessage().contains("V1 failed on "), next.getMessage());
    }

    /** A connection that works until it is rolled back, and is dead from then on. */
    private static Connection breakingOnRollback(Connection real) {
        boolean[] dead = {false};
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("rollback") || (dead[0] && !method.getName().equals("close"))) {
                        dead[0] = true;
                        throw new SQLException("connection lost");
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /**
     * The database gives up waiting for another instance's transaction as the lock row is first written (H2's lock
     * timeout, BUG-20261224-81): the run asks again, as it does for the lock itself, instead of stopping.
     */
    @Test
    void aLockWaitTimeoutOnTheFirstWriteOfTheLockRowIsRetried() throws Exception {
        scripts.put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        MigrationTarget target = target(url);
        List<Script> found = ScriptLocations.find(List.of("classpath:db/migration"), false, scripts.lister(),
                scripts.loader());
        int[] timeouts = {0};
        MigrationRun run = new MigrationRun(target, new HistoryTable(null), found, scripts.loader(),
                Duration.ofMillis(1), Duration.ofMinutes(5))
                .withLockConnection(real -> timingOutOnFirstInsert(real, timeouts));

        assertEquals(new MigrationResult(1, "1", false), run.migrate());

        assertEquals(1, timeouts[0], "the insert of the lock row timed out once");
        assertEquals(1, scalar(url, "SELECT COUNT(*) FROM " + TABLE + " WHERE installed_rank = 0"));
        assertEquals(List.of("1 create SUCCESS"), history(url));
    }

    /**
     * The first statement of a script meets a lock another session holds, as the holder's first DDL meets the lock of
     * {@code SYS} that a second instance's lost {@code CREATE TABLE} holds on H2 (BUG-20261224-81): nothing of the
     * script ran, and it starts again instead of being recorded as failed.
     */
    @Test
    void aLockWaitTimeoutAtTheFirstStatementOfAScriptStartsItAgain() throws Exception {
        scripts.put("V1__two.sql", "CREATE TABLE alpha (id INT PRIMARY KEY);\nCREATE TABLE beta (id INT PRIMARY KEY);");
        int[] attempts = {0};
        MigrationRun run = runWithWorkConnection(real -> timingOutOnce(real, "CREATE TABLE alpha", attempts));

        assertEquals(new MigrationResult(1, "1", false), run.migrate());

        assertEquals(2, attempts[0], "timed out once, then ran");
        assertEquals(List.of("1 two SUCCESS"), history(url));
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM beta"));
    }

    /**
     * A later statement of a script meets a lock: the statements before it may be committed already (H2 commits each
     * DDL statement), so the script is never run again: its failure is recorded, as for any other failure.
     */
    @Test
    void aLockWaitTimeoutAfterTheFirstStatementOfAScriptFailsIt() throws Exception {
        scripts.put("V1__two.sql", "CREATE TABLE alpha (id INT PRIMARY KEY);\nCREATE TABLE beta (id INT PRIMARY KEY);");
        int[] attempts = {0};
        MigrationRun run = runWithWorkConnection(real -> timingOutOnce(real, "CREATE TABLE beta", attempts));

        var failure = assertThrows(IllegalStateException.class, run::migrate);

        assertTrue(failure.getMessage().contains("failed at statement 2"), failure.getMessage());
        assertEquals(1, attempts[0], "never run again");
        assertEquals(List.of("1 two FAILED"), history(url));
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM alpha"), "the first statement ran once, and H2 kept it");
    }

    private MigrationRun runWithWorkConnection(java.util.function.UnaryOperator<Connection> wrapper) {
        List<Script> found = ScriptLocations.find(List.of("classpath:db/migration"), false, scripts.lister(),
                scripts.loader());
        return new MigrationRun(target(url), new HistoryTable(null), found, scripts.loader(), Duration.ofMillis(1),
                Duration.ofMinutes(5)).withWorkConnection(wrapper);
    }

    /** A connection whose statements fail once, as H2 does when it gives up waiting for a lock, on {@code sql}. */
    private static Connection timingOutOnce(Connection real, String sql, int[] attempts) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (!method.getName().equals("createStatement")) {
                        return result;
                    }
                    java.sql.Statement statement = (java.sql.Statement) result;
                    return java.lang.reflect.Proxy.newProxyInstance(java.sql.Statement.class.getClassLoader(),
                            new Class<?>[]{java.sql.Statement.class}, (p, m, a) -> {
                                if (m.getName().equals("execute") && ((String) a[0]).startsWith(sql)) {
                                    attempts[0]++;
                                    if (attempts[0] == 1) {
                                        throw new SQLException("Timeout trying to lock table \"SYS\"", "HYT00",
                                                50200);
                                    }
                                }
                                return invoke(statement, m, a);
                            });
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** A connection whose first {@code INSERT} fails as H2 does when it gives up waiting for a lock. */
    private static Connection timingOutOnFirstInsert(Connection real, int[] timeouts) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && timeouts[0] == 0
                            && ((String) args[0]).startsWith("INSERT INTO")) {
                        timeouts[0]++;
                        throw new SQLException("Timeout trying to lock table \"" + TABLE.toUpperCase(Locale.ROOT)
                                + "\"", "50200");
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    void aScriptWithAByteOrderMarkRuns() throws Exception {
        scripts.put("V1__create.sql", "\uFEFFCREATE TABLE item (id INT PRIMARY KEY);");

        assertEquals(new MigrationResult(1, "1", false), migrate(target(url)));
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM item"));
    }

    @Test
    void aScriptThatCannotBeSplitStopsTheStartBeforeAnythingIsCreated() throws Exception {
        scripts.put("V1__ok.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__open.sql", "/* src/*.sql */\nCREATE TABLE other (id INT);");

        var e = assertThrows(IllegalArgumentException.class, () -> migrate(defaultTarget));

        assertTrue(e.getMessage().contains("V2__open.sql"), e.getMessage());
        assertEquals(0, scalar(url, "SELECT COUNT(*) FROM information_schema.tables WHERE table_name IN ('"
                + TABLE.toUpperCase(Locale.ROOT) + "', 'ITEM')"));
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
