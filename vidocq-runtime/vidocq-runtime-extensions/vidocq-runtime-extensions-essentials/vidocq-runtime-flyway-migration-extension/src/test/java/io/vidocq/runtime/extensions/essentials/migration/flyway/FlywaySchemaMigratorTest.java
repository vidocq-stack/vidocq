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
package io.vidocq.runtime.extensions.essentials.migration.flyway;

import io.vidocq.runtime.extensions.essentials.migration.MigrationInfo;
import io.vidocq.runtime.extensions.essentials.migration.MigrationResult;
import io.vidocq.runtime.extensions.essentials.migration.MigrationTarget;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link FlywaySchemaMigrator} using an in-memory H2 database.
 */
class FlywaySchemaMigratorTest {

    @TempDir
    Path dir;

    @Test
    void migratesH2FromClasspathLocation() throws Exception {
        String url = url();
        MigrationResult r = new FlywaySchemaMigrator().migrate(
                new MigrationTarget("default", url, "sa", "", List.of("classpath:db/testmigration")));
        assertEquals(1, r.applied());
        assertEquals("1", r.version());
        assertFalse(r.nothingFound());
        assertEquals(0, count(url, "widget"));
    }

    @Test
    void historyTableNamesFlywaysTable() throws Exception {
        String url = url();
        MigrationResult r = new FlywaySchemaMigrator().migrate(new MigrationTarget("default", url, "sa", "",
                List.of("classpath:db/testmigration"), false, true, "custom_history"));
        assertEquals(1, r.applied());
        // Flyway quotes the names of its history table, so they keep their case
        assertEquals(1, count(url, "\"custom_history\" WHERE \"version\" = '1'"),
                "Flyway recorded its migration in the table named");
        assertThrows(SQLException.class, () -> count(url, "\"flyway_schema_history\""), "and in no other");
    }

    /** Flyway quotes the value as one identifier: {@code app.history} would be a table of that name, not a schema. */
    @Test
    void aHistoryTableWithASchemaIsRefusedNamingTheKey() {
        String url = url();
        MigrationTarget target = new MigrationTarget("default", url, "sa", "",
                List.of("classpath:db/testmigration"), false, true, "app.history");

        FlywaySchemaMigrator migrator = new FlywaySchemaMigrator();

        var e = assertThrows(IllegalStateException.class, () -> migrator.migrate(target));

        assertTrue(e.getMessage().contains("vidocq.migration.table"), e.getMessage());
        assertTrue(e.getMessage().contains("app.history"), e.getMessage());
        assertTrue(e.getMessage().contains("without a schema"), e.getMessage());
    }

    @Test
    void aHistoryTableWithASchemaOfANamedDatasourceNamesItsOwnKey() {
        MigrationTarget target = new MigrationTarget("audit", url(), "sa", "",
                List.of("classpath:db/testmigration"), false, true, "app.history");

        FlywaySchemaMigrator migrator = new FlywaySchemaMigrator();

        var e = assertThrows(IllegalStateException.class, () -> migrator.info(target));

        assertTrue(e.getMessage().contains("vidocq.migration.audit.table"), e.getMessage());
    }

    // ── vidocq#96 ─────────────────────────────────────────────────────────────

    @Test
    void aLoaderThatListsNoDirectoryLeavesFlywaysScannerWithNothing() {
        MigrationResult r = new FlywaySchemaMigrator().migrate(target(url(), "classpath:db/testmigration"),
                null, new NameOnlyLoader());
        assertEquals(0, r.applied());
        assertEquals("(none)", r.version());
        assertTrue(r.nothingFound(), "no migration found, none recorded: what VIDOCQ-MIG-001 reports");
    }

    @Test
    void theApplicationLayerListsWhatTheLoaderCannot() throws Exception {
        String url = url();
        MigrationResult r = new FlywaySchemaMigrator().migrate(target(url, "classpath:db/testmigration"),
                lister(Map.of("db/testmigration", List.of("db/testmigration/V1__create_widget.sql"))),
                new NameOnlyLoader());
        assertEquals(1, r.applied());
        assertEquals("1", r.version());
        assertEquals(0, count(url, "widget"));
    }

    @Test
    void theApplicationLayerFindsJavaMigrationsByName() throws Exception {
        String url = url();
        MigrationResult r = new FlywaySchemaMigrator().migrate(target(url, "classpath:db/testjava"),
                lister(Map.of("db/testjava", List.of("db/testjava/NotAMigration.class",
                        "db/testjava/V1__CreateGadget.class"))),
                new NameOnlyLoader());
        assertEquals(1, r.applied());
        assertEquals(0, count(url, "gadget"));
    }

    @Test
    void anUpToDateRestartKeepsItsVersion() {
        String url = url();
        MigrationTarget target = target(url, "classpath:db/testmigration");
        new FlywaySchemaMigrator().migrate(target);

        MigrationResult restart = new FlywaySchemaMigrator().migrate(target);

        assertEquals(0, restart.applied());
        assertEquals("1", restart.version(), "the current version, not (none)");
        assertFalse(restart.nothingFound());
    }

    @Test
    void aHistoryOfRepeatableMigrationsAloneIsNotNothingFound() {
        String url = url();
        MigrationTarget target = target(url, "classpath:db/testrepeatable");
        assertEquals(1, new FlywaySchemaMigrator().migrate(target).applied());

        MigrationResult restart = new FlywaySchemaMigrator().migrate(target);

        assertEquals(0, restart.applied());
        assertFalse(restart.nothingFound(), "no version, and nothing run, but the history holds a migration");
    }

    @Test
    void strictModeFailsOnALocationThatHoldsNothing() {
        MigrationTarget strict = new MigrationTarget("default", url(), "sa", "",
                List.of("classpath:db/nowhere"), true);
        FlywaySchemaMigrator migrator = new FlywaySchemaMigrator();
        FlywayException scanned = assertThrows(FlywayException.class, () -> migrator.migrate(strict));
        assertTrue(scanned.getMessage().contains("Unable to resolve location classpath:db/nowhere"),
                scanned.getMessage());

        Function<String, List<String>> nothing = lister(Map.of());
        NameOnlyLoader loader = new NameOnlyLoader();
        FlywayException listed = assertThrows(FlywayException.class, () -> migrator.migrate(strict, nothing, loader));
        assertTrue(listed.getMessage().contains("Unable to resolve location classpath:db/nowhere"),
                listed.getMessage());
    }

    /** The README {@code vidocq extension add migration-flyway} writes is no script (BUG-20261205-23). */
    @Test
    void strictModeFailsOnALocationThatHoldsOnlyAReadme() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("only-readme"));
        Files.writeString(folder.resolve("README.md"), "# db/migration");
        MigrationTarget scannedByFlyway = new MigrationTarget("default", url(), "sa", "",
                List.of("filesystem:" + folder), true);
        FlywaySchemaMigrator migrator = new FlywaySchemaMigrator();
        FlywayException scanned = assertThrows(FlywayException.class, () -> migrator.migrate(scannedByFlyway));
        assertTrue(scanned.getMessage().contains("holds a migration"), scanned.getMessage());

        MigrationTarget ofTheLayer = new MigrationTarget("default", url(), "sa", "",
                List.of("classpath:db/testmigration", "classpath:db/audit"), true);
        Function<String, List<String>> files = lister(Map.of(
                "db/testmigration", List.of("db/testmigration/V1__create_widget.sql"),
                "db/audit", List.of("db/audit/README.md")));
        NameOnlyLoader loader = new NameOnlyLoader();
        FlywayException listed = assertThrows(FlywayException.class, () -> migrator.migrate(ofTheLayer, files, loader));
        assertTrue(listed.getMessage().contains("classpath:db/audit: it holds no migration"), listed.getMessage());
    }

    /** A folder with a README only is the normal state of a new project: it stops nothing by default. */
    @Test
    void aLocationThatHoldsOnlyAReadmeIsReportedAsEmptyByDefault() {
        MigrationResult result = new FlywaySchemaMigrator().migrate(
                new MigrationTarget("default", url(), "sa", "", List.of("classpath:db/audit")),
                lister(Map.of("db/audit", List.of("db/audit/README.md"))), new NameOnlyLoader());

        assertTrue(result.nothingFound());
    }

    @Test
    void locationsThatAreNotAllClasspathAreLeftToFlywaysScanner() throws Exception {
        Path scripts = Files.createDirectories(dir.resolve("scripts"));
        Files.writeString(scripts.resolve("V2__create_gizmo.sql"), "CREATE TABLE gizmo (id INT PRIMARY KEY);");
        String url = url();
        MigrationResult r = new FlywaySchemaMigrator().migrate(
                new MigrationTarget("default", url, "sa", "",
                        List.of("classpath:db/testmigration", "filesystem:" + scripts)),
                lister(Map.of()), FlywaySchemaMigratorTest.class.getClassLoader());
        assertEquals(2, r.applied(), "the scanner lists both kinds; the layer's lister is not used");
        assertEquals(0, count(url, "gizmo"));
    }

    // ── vidocq#120: info and clean ─────────────────────────────────────────────

    @Test
    void infoListsTheAppliedAndThePendingMigrations() throws Exception {
        Path scripts = Files.createDirectories(dir.resolve("info"));
        Files.writeString(scripts.resolve("V1__create_widget.sql"), "CREATE TABLE widget (id INT PRIMARY KEY);");
        MigrationTarget target = new MigrationTarget("default", url(), "sa", "", List.of("filesystem:" + scripts));
        FlywaySchemaMigrator migrator = new FlywaySchemaMigrator();
        migrator.migrate(target);
        Files.writeString(scripts.resolve("V2__create_gizmo.sql"), "CREATE TABLE gizmo (id INT PRIMARY KEY);");

        MigrationInfo info = migrator.info(target);

        assertEquals(1, info.applied().size());
        MigrationInfo.Migration applied = info.applied().get(0);
        assertEquals("1", applied.version());
        assertEquals("create widget", applied.description());
        assertEquals("SQL", applied.type());
        assertEquals("Success", applied.state());
        assertFalse(applied.installedOn().isEmpty(), "an ISO-8601 instant");
        assertEquals(List.of(new MigrationInfo.Migration("2", "create gizmo", "SQL", "", "Pending")),
                info.pending());
    }

    @Test
    void cleanIsRefusedWhileCleanIsDisabledAndDropsNothing() throws Exception {
        String url = url();
        MigrationTarget target = target(url, "classpath:db/testmigration");
        new FlywaySchemaMigrator().migrate(target);
        assertTrue(target.cleanDisabled(), "the default, as Flyway's own");

        FlywaySchemaMigrator migrator = new FlywaySchemaMigrator();
        assertThrows(IllegalStateException.class, () -> migrator.clean(target));

        assertEquals(0, count(url, "widget"), "the table is still there");
    }

    @Test
    void cleanDropsTheSchemaWhenCleanIsNotDisabled() {
        String url = url();
        MigrationTarget target = new MigrationTarget("default", url, "sa", "", List.of("classpath:db/testmigration"),
                false, false);
        FlywaySchemaMigrator migrator = new FlywaySchemaMigrator();
        migrator.migrate(target);

        migrator.clean(target);

        assertThrows(SQLException.class, () -> count(url, "widget"));
        MigrationInfo info = migrator.info(target);
        assertTrue(info.applied().isEmpty(), "the schema history is gone too");
        assertEquals(1, info.pending().size());
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private static String url() {
        return "jdbc:h2:mem:flyway-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    }

    private static MigrationTarget target(String url, String location) {
        return new MigrationTarget("default", url, "sa", "", List.of(location));
    }

    /** The files of each directory, as the application layer would list them. */
    private static Function<String, List<String>> lister(Map<String, List<String>> files) {
        return directory -> files.getOrDefault(directory, List.of());
    }

    private static int count(String url, String table) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             var s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
