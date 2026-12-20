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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Docker-gated integration test for {@link VdsmltSchemaMigrator} against a real PostgreSQL instance: dollar-quoted
 * bodies, the lock that two instances share, and {@code clean}. Skips automatically when Docker is not usable.
 */
class VdsmltSchemaMigratorPostgresIT {

    private static PostgreSQLContainer postgres;

    @BeforeAll
    static void start() {
        String unusable = dockerProblem();
        assumeTrue(unusable == null, () -> "Docker is not usable here, skipping: " + unusable);
        postgres = new PostgreSQLContainer("postgres:16-alpine");
        postgres.start();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    /** Each test starts on an empty {@code public} schema. */
    @BeforeEach
    void emptySchema() throws SQLException {
        try (Connection c = connection(); var s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS public CASCADE");
            s.execute("CREATE SCHEMA public");
        }
    }

    @Test
    @Timeout(240)
    void aFunctionBodyHoldingSemicolonsRunsAsOneStatement() throws Exception {
        Scripts scripts = new Scripts()
                .put("V1__create.sql", """
                        CREATE TABLE item (id INT PRIMARY KEY, price INT);
                        INSERT INTO item VALUES (1, 10);""")
                .put("V2__function.sql", """
                        CREATE FUNCTION add_tax(price INT) RETURNS INT AS $$
                        BEGIN
                          -- a comment; with a semicolon
                          RETURN price + price / 10;
                        END;
                        $$ LANGUAGE plpgsql;
                        UPDATE item SET price = add_tax(price);""");

        MigrationResult first = migrate(scripts);

        assertEquals(new MigrationResult(2, "2", false), first);
        assertEquals(11, scalar("SELECT price FROM item WHERE id = 1"));
        assertEquals(new MigrationResult(0, "2", false), migrate(scripts), "a second run applies nothing");
        assertEquals(2, scalar("SELECT COUNT(*) FROM vdsmlt_schema_history WHERE installed_rank > 0"));
    }

    @Test
    @Timeout(240)
    void aScriptThatChangesTheSearchPathDoesNotRedirectTheHistory() throws Exception {
        Scripts scripts = new Scripts().put("V1__elsewhere.sql", """
                CREATE SCHEMA app;
                SELECT set_config('search_path', 'app', false);
                CREATE TABLE t (id INT);""");

        assertEquals(new MigrationResult(1, "1", false), migrate(scripts));

        assertEquals(1, scalar("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'app'"
                + " AND table_name = 't'"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM public.vdsmlt_schema_history WHERE installed_rank > 0"));
        assertEquals(new MigrationResult(0, "1", false), migrate(scripts), "a second run applies nothing");
    }

    @Test
    @Timeout(240)
    void aFailingScriptLeavesAFailureRowOnAnotherDatabaseToo() throws Exception {
        Scripts scripts = new Scripts()
                .put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__broken.sql", "INSERT INTO item VALUES (1);\nINSERT INTO nowhere VALUES (2);");

        var failure = assertThrows(IllegalStateException.class, () -> migrate(scripts));

        assertTrue(failure.getMessage().contains("statement 2"), failure.getMessage());
        assertEquals(1, scalar("SELECT COUNT(*) FROM vdsmlt_schema_history WHERE success = 0"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM item"), "PostgreSQL rolls the first statement back");
    }

    @Test
    @Timeout(240)
    void listAndCleanWork() throws Exception {
        Scripts scripts = new Scripts().put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
        migrate(scripts);

        MigrationInfo info = new VdsmltSchemaMigrator().info(target(false), scripts.lister(), scripts.loader());
        assertEquals(1, info.applied().size());
        assertEquals("Success", info.applied().getFirst().state());

        new VdsmltSchemaMigrator().clean(target(false), scripts.loader());

        assertEquals(0, scalar("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public'"));
        assertEquals(new MigrationResult(1, "1", false), migrate(scripts));
    }

    /**
     * A datasource working in {@code shop}, with {@code public} behind it on the search path: the clean empties
     * {@code shop}, and a table of {@code public} named like the history table, which an unqualified name reaches once
     * {@code shop} is empty, stays.
     */
    @Test
    @Timeout(240)
    void cleanOfAnotherSchemaLeavesATableOfTheSameNameInPublicAlone() throws Exception {
        try (Connection c = connection(); var s = c.createStatement()) {
            s.execute("CREATE SCHEMA shop");
            s.execute("CREATE TABLE public.vdsmlt_schema_history (id INT)");
            s.execute("INSERT INTO public.vdsmlt_schema_history VALUES (7)");
        }
        try {
            String url = postgres.getJdbcUrl();
            MigrationTarget shop = new MigrationTarget("default", url + (url.contains("?") ? "&" : "?")
                    + "currentSchema=shop,public", postgres.getUsername(), postgres.getPassword(), List.of(), false,
                    false);
            Scripts scripts = new Scripts().put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);");
            VdsmltSchemaMigrator migrator = new VdsmltSchemaMigrator();
            assertEquals(new MigrationResult(1, "1", false), migrator.migrate(shop, scripts.lister(), scripts.loader()));
            assertEquals(2, scalar("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'shop'"));

            migrator.clean(shop, scripts.loader());

            assertEquals(0, scalar("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'shop'"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM public.vdsmlt_schema_history WHERE id = 7"),
                    "the table of public is still there");
        } finally {
            try (Connection c = connection(); var s = c.createStatement()) {
                s.execute("DROP SCHEMA IF EXISTS shop CASCADE");
            }
        }
    }

    /**
     * The datasource's user owns the schema but may not create one: the {@code CREATE SCHEMA} of a clean fails after
     * the {@code DROP SCHEMA ... CASCADE}, which must not be left done.
     */
    @Test
    @Timeout(240)
    void aCleanWhoseCreateFailsDropsNothing() throws Exception {
        try (Connection c = connection(); var s = c.createStatement()) {
            s.execute("DROP ROLE IF EXISTS limited");
            s.execute("CREATE ROLE limited LOGIN PASSWORD 'limited'");
            s.execute("ALTER SCHEMA public OWNER TO limited");
            s.execute("CREATE TABLE public.keep (id INT)");
            s.execute("ALTER TABLE public.keep OWNER TO limited");
        }
        try {
            MigrationTarget limited = new MigrationTarget("default", postgres.getJdbcUrl(), "limited", "limited",
                    List.of(), false, false);

            VdsmltSchemaMigrator migrator = new VdsmltSchemaMigrator();
            ClassLoader loader = new Scripts().loader();

            assertThrows(IllegalStateException.class, () -> migrator.clean(limited, loader));

            assertEquals(1, scalar("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public'"
                    + " AND table_name = 'keep'"), "the schema and its table are still there");
        } finally {
            try (Connection c = connection(); var s = c.createStatement()) {
                s.execute("DROP SCHEMA IF EXISTS public CASCADE");
                s.execute("CREATE SCHEMA public");
                s.execute("DROP ROLE limited");
            }
        }
    }

    @Test
    @Timeout(240)
    void twoInstancesApplyEveryScriptOnce() throws Exception {
        Scripts scripts = new Scripts()
                .put("V1__create.sql", "CREATE TABLE item (id INT PRIMARY KEY);")
                .put("V2__slow.sql", "SELECT pg_sleep(2);\nINSERT INTO item SELECT g FROM generate_series(1, 1000) g;")
                .put("V3__more.sql", "INSERT INTO item SELECT g FROM generate_series(1001, 2000) g;");
        CountDownLatch go = new CountDownLatch(1);
        List<MigrationResult> results = new ArrayList<>();

        try (ExecutorService instances = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<MigrationResult>> started = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                started.add(instances.submit(() -> {
                    go.await();
                    return migrate(scripts);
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

        assertEquals(3, results.stream().mapToInt(MigrationResult::applied).sum(), results.toString());
        assertEquals(2000, scalar("SELECT COUNT(*) FROM item"));
        assertEquals(3, scalar("SELECT COUNT(*) FROM vdsmlt_schema_history WHERE installed_rank > 0"));
    }

    private static MigrationResult migrate(Scripts scripts) {
        return new VdsmltSchemaMigrator().migrate(target(true), scripts.lister(), scripts.loader());
    }

    private static MigrationTarget target(boolean cleanDisabled) {
        return new MigrationTarget("default", postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(),
                List.of(), false, cleanDisabled);
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static int scalar(String sql) throws SQLException {
        try (Connection c = connection(); var s = c.createStatement(); var rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    /**
     * Why Docker cannot be used here, or {@code null} when it can.
     *
     * <p>{@code isDockerAvailable()} starts Testcontainers' resource reaper on the way, and throws instead of
     * returning {@code false} when a daemon answers while the reaper cannot run: whatever it throws means one thing
     * for this test, no usable Docker, and the reason travels into the skip message.
     */
    private static String dockerProblem() {
        try {
            return DockerClientFactory.instance().isDockerAvailable() ? null : "no Docker daemon answered";
        } catch (RuntimeException | LinkageError unusable) {
            return unusable.getClass().getSimpleName() + ": " + unusable.getMessage();
        }
    }
}
