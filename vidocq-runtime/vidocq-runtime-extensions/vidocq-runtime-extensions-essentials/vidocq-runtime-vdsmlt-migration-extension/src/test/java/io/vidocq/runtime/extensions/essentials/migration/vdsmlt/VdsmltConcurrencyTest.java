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
}
