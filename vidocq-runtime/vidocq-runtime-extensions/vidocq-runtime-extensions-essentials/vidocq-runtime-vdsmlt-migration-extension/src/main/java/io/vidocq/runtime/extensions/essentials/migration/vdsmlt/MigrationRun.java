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

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * One run of {@code migrate} on one datasource: takes the lock on its own connection, then, on a connection of its
 * own, checks the history against the scripts and applies the pending scripts, each in a transaction.
 *
 * <p>The lock is a write to the lock row of the history table, kept in a transaction that is never committed: a
 * second instance blocks on the same row until this one ends, which works on every database that has row locks.
 */
final class MigrationRun {

    private static final System.Logger LOG = System.getLogger(MigrationRun.class.getName());
    /** The start of every line this class logs. */
    private static final String LOG_PREFIX = "vdsmlt: ";
    private static final int STATEMENT_EXCERPT = 200;

    private final MigrationTarget target;
    private final HistoryTable table;
    private final List<Script> scripts;
    private final ClassLoader loader;
    private final Duration retryEvery;
    private final Duration giveUpAfter;
    /** What the work connection is opened through; the tests break it to see a failure recorded all the same. */
    private UnaryOperator<Connection> workConnection = UnaryOperator.identity();
    /** What the lock connection is opened through; the tests make it fail as a database that gives up waiting. */
    private UnaryOperator<Connection> lockConnection = UnaryOperator.identity();

    /**
     * @param scripts     the scripts of the target's locations, in version order
     * @param loader      the loader that sees the JDBC drivers of the application
     * @param retryEvery  how long to wait before asking again for a lock another instance holds
     * @param giveUpAfter how long to ask in all
     */
    MigrationRun(MigrationTarget target, HistoryTable table, List<Script> scripts, ClassLoader loader,
                 Duration retryEvery, Duration giveUpAfter) {
        this.target = target;
        this.table = table;
        this.scripts = scripts;
        this.loader = loader;
        this.retryEvery = retryEvery;
        this.giveUpAfter = giveUpAfter;
    }

    /** For the tests: the work connection, wrapped. */
    MigrationRun withWorkConnection(UnaryOperator<Connection> wrapper) {
        this.workConnection = wrapper;
        return this;
    }

    /** For the tests: the lock connection, wrapped. */
    MigrationRun withLockConnection(UnaryOperator<Connection> wrapper) {
        this.lockConnection = wrapper;
        return this;
    }

    MigrationResult migrate() {
        try (Connection lock = lockConnection.apply(connect())) {
            lock.setAutoCommit(false);
            try {
                retryWhileLockWaitFails(lock, () -> table.create(lock));
                retryWhileLockWaitFails(lock, () -> table.lock(lock));
                try (Connection work = workConnection.apply(connect())) {
                    work.setAutoCommit(false);
                    return migrate(work);
                }
            } finally {
                rollbackQuietly(lock);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(where() + "the migration failed: " + e.getMessage(), e);
        }
    }

    /**
     * The history and the scripts still to run, on one connection, with no lock: nothing is created, and a
     * database that has no history table yet has no applied migration.
     */
    MigrationInfo info() {
        try (Connection c = connect()) {
            List<HistoryTable.Row> rows = table.exists(c) ? table.rows(c) : List.of();
            List<MigrationInfo.Migration> applied = rows.stream()
                    .map(row -> new MigrationInfo.Migration(row.version(), row.description(), "SQL",
                            row.installedOn() == null ? "" : row.installedOn().toInstant().toString(),
                            row.success() ? "Success" : "Failed"))
                    .toList();
            List<MigrationInfo.Migration> pending = scripts.stream()
                    .filter(script -> rows.stream().noneMatch(
                            row -> Script.VERSION_ORDER.compare(row.version(), script.version()) == 0))
                    .map(script -> new MigrationInfo.Migration(script.version(), script.description(), "SQL", "",
                            "Pending"))
                    .toList();
            return new MigrationInfo(applied, pending);
        } catch (SQLException e) {
            throw new IllegalStateException(where() + "the migrations could not be listed: " + e.getMessage(), e);
        }
    }

    private Connection connect() throws SQLException {
        return ApplicationDrivers.connect(target.jdbcUrl(), target.username(), target.password(), loader);
    }

    /**
     * Runs a step of the lock connection (creating the history table and its lock row, then writing the lock row),
     * asking again every {@link #retryEvery} when the database gives up waiting for another instance's transaction,
     * as H2's lock timeout does; PostgreSQL waits as long as it takes.
     */
    private void retryWhileLockWaitFails(Connection lock, LockStep step) throws SQLException {
        long deadline = System.nanoTime() + giveUpAfter.toNanos();
        while (true) {
            try {
                step.run();
                return;
            } catch (SQLException e) {
                try {
                    lock.rollback();
                } catch (SQLException rollbackFailed) {
                    e.addSuppressed(rollbackFailed);
                }
                if (!lockWaitFailed(e)) {
                    throw e;
                }
                if (System.nanoTime() - deadline >= 0) {
                    throw new IllegalStateException(where() + "another instance holds the migration lock of "
                            + table.name() + " on datasource " + target.dataSourceName() + ": wait for it to finish,"
                            + " or, if it died, end its transaction", e);
                }
                pause();
            }
        }
    }

    /** A statement or two on the lock connection, run again when the database gives up waiting for a lock. */
    @FunctionalInterface
    private interface LockStep {
        void run() throws SQLException;
    }

    private void pause() {
        try {
            Thread.sleep(retryEvery);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(where() + "interrupted while waiting for a lock another instance holds",
                    e);
        }
    }

    /** Whether the database gave up waiting for a lock, or chose this statement to break a deadlock. */
    static boolean lockWaitFailed(SQLException failure) {
        for (SQLException e = failure; e != null; e = e.getNextException()) {
            String state = e.getSQLState() == null ? "" : e.getSQLState();
            if (state.equals("50200") || state.equals("90131") || state.equals("55P03") || state.equals("HYT00")
                    || state.equals("HY008") || state.startsWith("40") || e.getErrorCode() == 1205
                    || e.getErrorCode() == 1213) {
                return true;
            }
        }
        return false;
    }

    private MigrationResult migrate(Connection work) throws SQLException {
        List<HistoryTable.Row> rows = table.rows(work);
        work.commit();
        List<Script> pending = validate(rows, work);
        List<String> versions = new ArrayList<>();
        rows.forEach(row -> versions.add(row.version()));
        int rank = rows.isEmpty() ? HistoryTable.LOCK_RANK : rows.getLast().rank();
        // a script may change the session's schema: the history is always written in the one it started in
        String schema = work.getSchema();
        for (Script script : pending) {
            apply(work, script, ++rank, schema);
            versions.add(script.version());
        }
        String latest = versions.stream().max(Script.VERSION_ORDER).orElse("(none)");
        return new MigrationResult(pending.size(), latest, scripts.isEmpty() && rows.isEmpty());
    }

    /**
     * Checks what the history says against the scripts, stopping at the first problem, and writes the checksums
     * the history did not know yet.
     *
     * @return the scripts not applied yet, in version order
     */
    private List<Script> validate(List<HistoryTable.Row> rows, Connection work) throws SQLException {
        for (HistoryTable.Row row : rows) {
            if (!row.success()) {
                throw new IllegalStateException(where() + "V" + row.version() + " failed on " + row.installedOn()
                        + ". Fix the schema by hand, delete its row (installed_rank = " + row.rank() + ") from "
                        + table.name() + ", then start again");
            }
        }
        String latest = null;
        List<HistoryTable.Row> unknownChecksum = new ArrayList<>();
        List<Script> pending = new ArrayList<>(scripts);
        for (HistoryTable.Row row : rows) {
            Script script = scriptOf(row.version()).orElseThrow(() -> new IllegalStateException(where() + "V"
                    + row.version() + " is applied but no script has that version any more: restore it, or, if it"
                    + " was removed on purpose, delete its row (installed_rank = " + row.rank() + ") from "
                    + table.name()));
            pending.remove(script);
            if (row.checksum().isEmpty()) {
                unknownChecksum.add(row);
            } else if (!row.checksum().equals(script.checksum())) {
                throw new IllegalStateException(where() + "V" + row.version() + " (" + script.path() + ") was"
                        + " changed after it was applied. Revert it, or, if the change is intended and already in the"
                        + " database, run: UPDATE " + table.name() + " SET checksum = '" + script.checksum()
                        + "' WHERE installed_rank = " + row.rank());
            }
            if (latest == null || Script.VERSION_ORDER.compare(row.version(), latest) > 0) {
                latest = row.version();
            }
        }
        for (Script script : pending) {
            if (latest != null && Script.VERSION_ORDER.compare(script.version(), latest) < 0) {
                throw new IllegalStateException(where() + "V" + script.version() + " is older than the latest applied"
                        + " version V" + latest + ": give it a later version");
            }
        }
        for (HistoryTable.Row row : unknownChecksum) {
            Script script = scriptOf(row.version()).orElseThrow();
            table.setChecksum(work, row.rank(), script.checksum());
            work.commit();
            LOG.log(System.Logger.Level.INFO, LOG_PREFIX + target.dataSourceName() + " recorded the checksum of V"
                    + row.version() + " (" + script.path() + ")");
        }
        return pending;
    }

    private Optional<Script> scriptOf(String version) {
        return scripts.stream().filter(script -> Script.VERSION_ORDER.compare(script.version(), version) == 0)
                .findFirst();
    }

    /**
     * Runs a script and records it, in one transaction; on a failure, records the failure in another.
     *
     * <p>When the database gives up waiting for a lock at the first statement, nothing of the script ran: the
     * transaction held nothing else, and it is rolled back. The script then starts again every {@link #retryEvery},
     * until {@link #giveUpAfter}, as the lock does. On H2, the {@code CREATE TABLE} of the history table that another
     * instance lost holds the lock of {@code SYS}, which every DDL statement takes, until that statement ends
     * (BUG-20261224-81). A later statement is never run again: what the ones before it did may be committed already.
     */
    private void apply(Connection work, Script script, int rank, String schema) {
        long deadline = System.nanoTime() + giveUpAfter.toNanos();
        while (!applyOnce(work, script, rank, schema, deadline)) {
            pause();
        }
    }

    /**
     * @return {@code false} when the first statement met a lock another session holds, the transaction is rolled
     *         back and there is time left to ask again
     */
    private boolean applyOnce(Connection work, Script script, int rank, String schema, long deadline) {
        long start = System.nanoTime();
        int number = 0;
        String statement = "";
        try {
            for (String next : SqlSplitter.split(script.text())) {
                statement = next;
                number++;
                try (Statement execution = work.createStatement()) {
                    execution.execute(next);
                }
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            restoreSchema(work, schema);
            table.write(work, rank, script, millis, true);
            work.commit();
            LOG.log(System.Logger.Level.INFO, LOG_PREFIX + target.dataSourceName() + " applied V" + script.version()
                    + " (" + script.description() + ") in " + millis + " ms");
            return true;
        } catch (SQLException e) {
            if (number == 1 && lockWaitFailed(e) && System.nanoTime() - deadline < 0
                    && rolledBackToTryAgain(work, script, schema, e)) {
                return false;
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            try {
                work.rollback();
                restoreSchema(work, schema);
                table.write(work, rank, script, millis, false);
                work.commit();
            } catch (SQLException again) {
                // the work connection is gone: the failure row goes in on a connection of its own
                e.addSuppressed(again);
                recordFailureAlone(script, rank, millis, e);
            }
            throw new IllegalStateException(where() + "V" + script.version() + " (" + script.path() + ") failed at"
                    + " statement " + number + ": " + excerpt(statement) + " -- " + e.getMessage() + ". Fix the"
                    + " schema by hand, delete the row of V" + script.version() + " (installed_rank = " + rank
                    + ") from " + table.name() + ", then start again", e);
        }
    }

    /**
     * Rolls back a script whose first statement met a lock another session holds, so that it can start again.
     *
     * @return {@code false} when the work connection could not be rolled back: the failure is then recorded
     */
    private boolean rolledBackToTryAgain(Connection work, Script script, String schema, SQLException failure) {
        try {
            work.rollback();
            restoreSchema(work, schema);
        } catch (SQLException rollbackFailed) {
            failure.addSuppressed(rollbackFailed);
            return false;
        }
        LOG.log(System.Logger.Level.INFO, LOG_PREFIX + target.dataSourceName() + " V" + script.version() + " ("
                + script.path() + ") waits for a lock another session holds: " + failure.getMessage()
                + ". Nothing of it ran; it starts again in " + retryEvery.toMillis() + " ms");
        return true;
    }

    /** Writes the failure row in a transaction of its own; if that fails too, says so in {@code failure}. */
    private void recordFailureAlone(Script script, int rank, long millis, SQLException failure) {
        try (Connection alone = connect()) {
            alone.setAutoCommit(false);
            table.write(alone, rank, script, millis, false);
            alone.commit();
        } catch (SQLException second) {
            failure.addSuppressed(second);
        }
    }

    /** Puts the session back in the schema the run started in, when the connection knows it. */
    private static void restoreSchema(Connection work, String schema) throws SQLException {
        if (schema != null) {
            work.setSchema(schema);
        }
    }

    private static String excerpt(String statement) {
        return statement.length() <= STATEMENT_EXCERPT ? statement : statement.substring(0, STATEMENT_EXCERPT) + "...";
    }

    /** What every message starts with: the datasource and the table. */
    private String where() {
        return "vdsmlt: datasource " + target.dataSourceName() + ", table " + table.name() + ": ";
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.DEBUG, "vdsmlt: the lock transaction could not be rolled back", e);
        }
    }
}
