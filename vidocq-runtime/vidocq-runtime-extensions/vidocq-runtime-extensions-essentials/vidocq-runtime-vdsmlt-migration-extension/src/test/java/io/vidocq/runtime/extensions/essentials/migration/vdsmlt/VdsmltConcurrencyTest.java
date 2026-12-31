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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two instances starting together on one database apply each script once. */
class VdsmltConcurrencyTest {

    @TempDir
    Path dir;

    /**
     * How long the instance that waits asks for the lock again. Not the 60 s of production: on a loaded CI runner
     * the scripts below took 51 s instead of half a second (BUG-20261224-81), and the waiter gave up. The test
     * proves that it waits, not how fast the holder is; {@link Timeout} alone stops a waiter that never gets it.
     */
    private static final Duration WAIT_AS_LONG_AS_THE_TEST = Duration.ofMinutes(10);

    @Test
    @Timeout(600)
    void twoInstancesOnOneFileDatabaseApplyEveryScriptOnce() throws Exception {
        // a short lock timeout: the instance that waits meets it, and must retry rather than fail
        String url = "jdbc:h2:file:" + dir.resolve("db") + ";LOCK_TIMEOUT=50";
        Scripts scripts = new Scripts()
                .put("V1__create.sql", "CREATE TABLE big (id INT PRIMARY KEY, doubled INT);")
                .put("V2__slow.sql", "INSERT INTO big SELECT X, X * 2 FROM SYSTEM_RANGE(1, 300000);")
                .put("V3__index.sql", "CREATE INDEX big_doubled ON big (doubled);")
                .put("V4__more.sql", "INSERT INTO big SELECT X + 300000, X FROM SYSTEM_RANGE(1, 100000);")
                .put("V5__last.sql", "CREATE TABLE marker (id INT PRIMARY KEY);");
        MigrationTarget target = new MigrationTarget("default", url, "sa", "", List.of());
        CountDownLatch go = new CountDownLatch(1);

        List<MigrationResult> results = new ArrayList<>();
        try (ExecutorService instances = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<MigrationResult>> started = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                started.add(instances.submit(() -> {
                    go.await();
                    return new VdsmltSchemaMigrator(Duration.ofMillis(500), WAIT_AS_LONG_AS_THE_TEST)
                            .migrate(target, scripts.lister(), scripts.loader());
                }));
            }
            go.countDown();
            for (Future<MigrationResult> future : started) {
                try {
                    results.add(future.get());
                } catch (ExecutionException e) {
                    throw new AssertionError("an instance failed instead of waiting", e.getCause());
                }
            }
        }

        assertEquals(5, results.stream().mapToInt(MigrationResult::applied).sum(), results.toString());
        assertTrue(results.stream().allMatch(r -> r.version().equals("5")), results.toString());
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*), COUNT(DISTINCT version), MIN(success) FROM"
                     + " vdsmlt_schema_history WHERE installed_rank > 0")) {
            assertTrue(rs.next());
            assertEquals(5, rs.getInt(1), "one history row per script");
            assertEquals(5, rs.getInt(2));
            assertEquals(1, rs.getInt(3));
        }
    }

    /**
     * The instance that lost the race to create the history table is still in its {@code CREATE TABLE} when the one
     * that won reaches its first script: on H2 that statement holds the exclusive lock of {@code SYS}, which every
     * DDL statement needs, and the holder's first statement gives up after {@code LOCK_TIMEOUT} (BUG-20261224-81,
     * run 12298 of #1515). Nothing of the script ran: the holder starts it again instead of recording a failure.
     * {@link StallingLostCreation} keeps the losing statement where a thread the scheduler does not run would stay.
     */
    @Test
    @Timeout(600)
    void theFirstScriptWaitsForTheCreationOfTheHistoryTableThatLost() throws Exception {
        StallingLostCreation.reset();
        String url = "jdbc:h2:file:" + dir.resolve("db") + ";LOCK_TIMEOUT=50;DATABASE_EVENT_LISTENER='"
                + StallingLostCreation.class.getName() + "'";
        Scripts scripts = new Scripts()
                .put("V1__create.sql", "CREATE TABLE big (id INT PRIMARY KEY, doubled INT);")
                .put("V2__fill.sql", "INSERT INTO big VALUES (1, 2);");
        MigrationTarget target = new MigrationTarget("default", url, "sa", "", List.of());
        List<Script> found = ScriptLocations.find(List.of("classpath:db/migration"), false, scripts.lister(),
                scripts.loader());
        CountDownLatch loserFoundNoTable = new CountDownLatch(1);
        CountDownLatch winnerCreatedIt = new CountDownLatch(1);

        MigrationRun loser = new MigrationRun(target, new HistoryTable(null), found, scripts.loader(),
                Duration.ofMillis(10), WAIT_AS_LONG_AS_THE_TEST)
                // its first statement is the CREATE: it found no table, and runs it once the winner has created it
                .withLockConnection(real -> beforeFirst(real, "createStatement", () -> {
                    loserFoundNoTable.countDown();
                    winnerCreatedIt.await();
                }));
        MigrationRun winner = new MigrationRun(target, new HistoryTable(null), found, scripts.loader(),
                Duration.ofMillis(10), WAIT_AS_LONG_AS_THE_TEST)
                // its first commit ends its CREATE of the history table
                .withLockConnection(real -> afterFirst(real, "commit", winnerCreatedIt::countDown))
                // it holds the migration lock: its scripts start once the losing CREATE holds SYS
                .withWorkConnection(real -> beforeFirst(real, "createStatement",
                        StallingLostCreation::awaitHoldingSys));

        try (ExecutorService instances = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<MigrationResult> lost = instances.submit(loser::migrate);
            loserFoundNoTable.await();
            Future<MigrationResult> won = instances.submit(winner::migrate);
            MigrationResult holder;
            try {
                holder = won.get();
            } catch (ExecutionException e) {
                throw new AssertionError("the instance holding the lock failed instead of waiting", e.getCause());
            }
            assertEquals(new MigrationResult(2, "2", false), holder);
            assertEquals(new MigrationResult(0, "2", false), lost.get());
        }

        assertTrue(StallingLostCreation.firstTimedOut().startsWith("CREATE TABLE big"),
                "the holder's first statement met the lock of SYS: " + StallingLostCreation.firstTimedOut());
        try (Connection c = DriverManager.getConnection(url, "sa", ""); var s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*), MIN(success) FROM vdsmlt_schema_history"
                     + " WHERE installed_rank > 0")) {
            assertTrue(rs.next());
            assertEquals(2, rs.getInt(1), "one history row per script, no failure row");
            assertEquals(1, rs.getInt(2));
        }
    }

    /** A step a connection wrapper runs; it may wait. */
    @FunctionalInterface
    private interface Gate {
        void pass() throws InterruptedException;
    }

    /** {@code real}, which runs {@code gate} before its first call of {@code method}. */
    private static Connection beforeFirst(Connection real, String method, Gate gate) {
        return wrapped(real, method, gate, true);
    }

    /** {@code real}, which runs {@code gate} after its first call of {@code method}. */
    private static Connection afterFirst(Connection real, String method, Runnable gate) {
        return wrapped(real, method, gate::run, false);
    }

    private static Connection wrapped(Connection real, String gated, Gate gate, boolean before) {
        AtomicBoolean passed = new AtomicBoolean();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    boolean first = method.getName().equals(gated) && passed.compareAndSet(false, true);
                    if (first && before) {
                        gate.pass();
                    }
                    Object result;
                    try {
                        result = method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (first && !before) {
                        gate.pass();
                    }
                    return result;
                });
    }
}
