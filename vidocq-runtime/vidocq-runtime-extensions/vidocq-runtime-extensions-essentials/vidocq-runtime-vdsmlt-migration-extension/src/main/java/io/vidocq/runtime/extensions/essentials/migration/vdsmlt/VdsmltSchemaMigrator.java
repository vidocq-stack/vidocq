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
import io.vidocq.runtime.extensions.essentials.migration.MigrationResult;
import io.vidocq.runtime.extensions.essentials.migration.MigrationTarget;
import io.vidocq.runtime.extensions.essentials.migration.SchemaMigrator;
import io.vidocq.runtime.spi.ApplicationLayer;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;

/**
 * VDSMLT, the Vidocq light schema migration tool: a {@link SchemaMigrator} that applies versioned SQL scripts with
 * nothing but {@code java.sql}.
 */
public final class VdsmltSchemaMigrator implements SchemaMigrator {

    private static final String DEFAULT_LOCATION = "classpath:db/migration";
    private static final Duration LOCK_RETRY = Duration.ofMillis(500);
    private static final Duration LOCK_GIVE_UP = Duration.ofSeconds(60);

    private final Duration lockRetry;
    private final Duration lockGiveUp;

    /** Called by the {@link java.util.ServiceLoader}: asks again for a held lock every 500 ms, for 60 s. */
    public VdsmltSchemaMigrator() {
        this(LOCK_RETRY, LOCK_GIVE_UP);
    }

    /** With the lock wait given, for the tests. */
    VdsmltSchemaMigrator(Duration lockRetry, Duration lockGiveUp) {
        this.lockRetry = lockRetry;
        this.lockGiveUp = lockGiveUp;
    }

    @Override
    public String engine() {
        return "vdsmlt";
    }

    @Override
    public List<String> defaultLocations() {
        return List.of(DEFAULT_LOCATION);
    }

    @Override
    public MigrationResult migrate(MigrationTarget t) {
        return migrate(t, currentLister(), applicationLoader());
    }

    /**
     * {@link #migrate(MigrationTarget)} with the application's files and loader given, for the tests.
     *
     * @param lister the files under a directory of the application layer, or {@code null} without a layer, where
     *               the loader's directories are scanned
     * @param loader the loader the scripts are read and the JDBC drivers are found with
     */
    MigrationResult migrate(MigrationTarget t, Function<String, List<String>> lister, ClassLoader loader) {
        List<Script> scripts = ScriptLocations.find(locations(t), t.failOnMissingLocations(), lister, loader);
        return new MigrationRun(t, new HistoryTable(t.historyTable()), scripts, loader, lockRetry, lockGiveUp)
                .migrate();
    }

    /** The migrations the history records, and the scripts still to run; takes no lock and creates nothing. */
    @Override
    public MigrationInfo info(MigrationTarget t) {
        return info(t, currentLister(), applicationLoader());
    }

    /** {@link #info(MigrationTarget)} with the application's files and loader given, for the tests. */
    MigrationInfo info(MigrationTarget t, Function<String, List<String>> lister, ClassLoader loader) {
        // not strict: a listing never stops on an empty location, the migration did if it was to
        List<Script> scripts = ScriptLocations.find(locations(t), false, lister, loader);
        return new MigrationRun(t, new HistoryTable(t.historyTable()), scripts, loader, lockRetry, lockGiveUp).info();
    }

    /**
     * Drops every object of the schema, and the history table: {@code DROP ALL OBJECTS} on H2, the current schema
     * dropped and created again on PostgreSQL.
     *
     * @throws IllegalStateException         when the target's {@code cleanDisabled} is {@code true}
     * @throws UnsupportedOperationException on any other database
     */
    @Override
    public void clean(MigrationTarget t) {
        clean(t, applicationLoader());
    }

    /** {@link #clean(MigrationTarget)} with the application's loader given, for the tests. */
    void clean(MigrationTarget t, ClassLoader loader) {
        if (t.cleanDisabled()) {
            throw new IllegalStateException("clean is disabled for datasource " + t.dataSourceName());
        }
        HistoryTable table = new HistoryTable(t.historyTable());
        try (Connection c = ApplicationDrivers.connect(t.jdbcUrl(), t.username(), t.password(), loader)) {
            List<String> statements = SchemaCleaner.statements(c.getMetaData().getDatabaseProductName(),
                    c.getSchema(), table.name());
            // one transaction where the database has transactional DDL (PostgreSQL): a failed CREATE SCHEMA must not
            // leave the DROP SCHEMA done
            c.setAutoCommit(false);
            executeAll(c, statements);
        } catch (SQLException e) {
            throw new IllegalStateException("vdsmlt: datasource " + t.dataSourceName()
                    + " could not be cleaned: " + e.getMessage(), e);
        }
    }

    /** Runs {@code statements} in the transaction of {@code c} and commits, or rolls back on the first failure. */
    private static void executeAll(Connection c, List<String> statements) throws SQLException {
        try {
            for (String sql : statements) {
                execute(c, sql);
            }
            c.commit();
        } catch (SQLException e) {
            rollbackKeeping(c, e);
            throw e;
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Rolls back; a rollback that fails too is kept as suppressed on {@code failure}, which is thrown after. */
    private static void rollbackKeeping(Connection c, SQLException failure) {
        try {
            c.rollback();
        } catch (SQLException rollbackFailed) {
            failure.addSuppressed(rollbackFailed);
        }
    }

    private static List<String> locations(MigrationTarget t) {
        return t.locations().isEmpty() ? List.of(DEFAULT_LOCATION) : t.locations();
    }

    /**
     * What lists the files of the application's modules, or {@code null} in a class-path launch: the modules of the
     * application layer, or, in a launch with one layer such as a jlink image, those of the application module's
     * layer. Neither lists a directory through its class loader.
     */
    private static Function<String, List<String>> currentLister() {
        return ApplicationLayer.home()
                .<Function<String, List<String>>>map(layer -> directory -> ApplicationLayer.list(layer, directory))
                .orElse(null);
    }

    /** The context class loader, the application's; the extension's own when there is none. */
    static ClassLoader applicationLoader() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return context != null ? context : VdsmltSchemaMigrator.class.getClassLoader();
    }
}
