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
package io.vidocq.runtime.extensions.jakartaee.mansart.pool;

import io.vidocq.jakartaee.mansart.pool.PoolConfig;
import io.vidocq.runtime.extensions.jakartaee.mansart.pool.TestContexts.ReportContext;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.resource.ResourceDefinition;
import io.vidocq.runtime.spi.resource.ResourceDefinitionFile;
import io.vidocq.runtime.spi.resource.ResourceDefinitions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pools of the {@code @DataSourceDefinition}s the build listed: opened as any named pool, the configuration first. */
class DefinedDataSourcesTest {

    private static final String POOL = "jdbc/orders";
    private static final String PASSWORD = "pw-0rders-1";
    private static final String PROPERTY = "pr0perty-1";
    private static final ResourceDefinition ORDERS = annotation("java:app/jdbc/orders",
            Map.of("url", "jdbc:h2:mem:defined-orders", "user", "sa", "password", PASSWORD, "maxPoolSize", "4"),
            Map.of("DB_CLOSE_DELAY", "-1"));

    @TempDir
    private Path application;
    @TempDir
    private Path library;

    private final MansartPoolExtension extension = new MansartPoolExtension();
    private final ClassLoader before = Thread.currentThread().getContextClassLoader();
    private URLClassLoader deployment;

    @BeforeEach
    void deploy() throws IOException {
        deployment = new URLClassLoader(new URL[] {application.toUri().toURL(), library.toUri().toURL()}, before);
        Thread.currentThread().setContextClassLoader(deployment);
    }

    @AfterEach
    void undeploy() throws IOException {
        extension.onStop();
        Thread.currentThread().setContextClassLoader(before);
        deployment.close();
    }

    /** A {@code @DataSourceDefinition} as the build's processor writes it. */
    private static ResourceDefinition annotation(String name, Map<String, String> values,
            Map<String, String> properties) {
        return new ResourceDefinition("datasource", name, "@DataSourceDefinition", values, properties);
    }

    /** What the processor writes when it compiles a module with a definition. */
    private static void define(Path module, ResourceDefinition definition) throws IOException {
        Path file = module.resolve(ResourceDefinitionFile.path("datasource"));
        Files.createDirectories(file.getParent());
        Files.writeString(file, ResourceDefinitionFile.write(List.of(definition)));
    }

    private PoolConfig configured(String... keysAndValues) {
        extension.configure(TestContexts.config(keysAndValues));
        return extension.namedConfigs().get(POOL);
    }

    @Test
    void aDefinitionOpensItsPool() throws Exception {
        define(application, ORDERS);
        PoolConfig config = configured();

        assertEquals("jdbc:h2:mem:defined-orders", config.jdbcUrl());
        assertEquals("sa", config.username());
        assertEquals(PASSWORD, config.password());
        assertEquals(4, config.maxSize());
        assertEquals(Map.of("DB_CLOSE_DELAY", "-1"), config.driverProperties());
        extension.beforeStart(new VaubanCustomizer());
        try (var connection = NamedDataSourceRegistry.require(POOL).getConnection()) {
            assertTrue(connection.isValid(1));
        }
    }

    /** The credentials of one database never go to another. */
    @Test
    void aConfiguredUrlLeavesTheDefinitionOutWhole() throws IOException {
        define(application, ORDERS);
        PoolConfig config = configured("vidocq.pool.jdbc/orders.url", "jdbc:h2:mem:configured");

        assertEquals("jdbc:h2:mem:configured", config.jdbcUrl());
        assertNull(config.username());
        assertNull(config.password());
        assertEquals(10, config.maxSize());
        assertEquals(Map.of(), config.driverProperties());
    }

    @Test
    void theReportSaysWhereAPoolComesFromWhileItRuns() throws IOException {
        define(application, ORDERS);
        configured();
        extension.beforeStart(new VaubanCustomizer());
        assertEquals("@DataSourceDefinition java:app/jdbc/orders", report().value("jdbc/orders defined by"));
        extension.onStop();

        configured("vidocq.pool.jdbc/orders.url", "jdbc:h2:mem:configured");
        extension.beforeStart(new VaubanCustomizer());
        assertNull(report().value("jdbc/orders defined by"), "the configuration gives the pool");
        extension.onStop();

        define(application, annotation("java:app/jdbc/orders", Map.of(), Map.of()));
        configured();
        extension.onStop();
        assertEquals(List.of(), report().anomalies(), "a stopped extension reports nothing");
    }

    private RecordedSection report() {
        RecordedSection section = new RecordedSection();
        extension.contribute(ReportContext.detailed(LaunchMode.DEV), section);
        return section;
    }

    @Test
    void anyOtherConfiguredKeyWinsOverItsCounterpart() throws IOException {
        define(application, ORDERS);
        PoolConfig config = configured("vidocq.pool.jdbc/orders.password", "other", "vidocq.pool.jdbc/orders.maxSize", "7",
                "vidocq.pool.jdbc/orders.acquireTimeout", "PT1S");

        assertEquals("jdbc:h2:mem:defined-orders", config.jdbcUrl());
        assertEquals("sa", config.username());
        assertEquals("other", config.password());
        assertEquals(7, config.maxSize());
        assertEquals(Duration.ofSeconds(1), config.acquireTimeout());
    }

    @Test
    void aDefinitionWithoutAUrlOpensNothingAndSaysWhichKeyToSet() throws IOException {
        define(application, annotation("java:app/jdbc/orders", Map.of("user", "sa"), Map.of()));

        assertNull(configured());
        extension.beforeStart(new VaubanCustomizer());
        String anomalies = report().anomalies().toString();
        assertTrue(anomalies.contains("MANSART-POOL-003") && anomalies.contains("java:app/jdbc/orders")
                && anomalies.contains("vidocq.pool.jdbc/orders.url"), anomalies);
    }

    /** What a server accepts must not be refused because of a default of Mansart. */
    @Test
    void aDefaultOfThePoolGivesWayToTheDefinition() throws IOException {
        define(application, annotation("java:app/jdbc/orders",
                Map.of("url", "jdbc:h2:mem:o", "minPoolSize", "20", "maxIdleTime", "7200"), Map.of()));
        PoolConfig config = configured();

        assertEquals(20, config.minIdle());
        assertEquals(20, config.maxSize());
        assertEquals(Duration.ofHours(2), config.idleTimeout());
        assertEquals(Duration.ofHours(2), config.maxLifetime());
    }

    @Test
    void aSizeOrATimeThatMeansNothingIsTheDefault() throws IOException {
        define(application, annotation("java:app/jdbc/orders",
                Map.of("url", "jdbc:h2:mem:o", "minPoolSize", "-5", "maxPoolSize", "0", "maxIdleTime", "0"), Map.of()));
        PoolConfig config = configured();

        assertEquals(0, config.minIdle());
        assertEquals(10, config.maxSize());
        assertEquals(Duration.ofMinutes(10), config.idleTimeout());
    }

    @Test
    void aRestoredPoolIsOpenAgain() throws Exception {
        define(application, ORDERS);
        configured();
        extension.beforeStart(new VaubanCustomizer());
        extension.suspend();
        extension.resume();

        assertEquals("jdbc:h2:mem:defined-orders", extension.namedConfigs().get(POOL).jdbcUrl());
        try (var connection = NamedDataSourceRegistry.require(POOL).getConnection()) {
            assertTrue(connection.isValid(1));
        }
    }

    /** A module in two layers is found twice. */
    @Test
    void theSameDefinitionTwiceIsOne() throws IOException {
        define(application, ORDERS);
        define(library, ORDERS);
        configured();

        assertEquals(Set.of(POOL), extension.namedConfigs().keySet());
    }

    @Test
    void twoDefinitionsOfOnePoolRefuseTheStart() throws IOException {
        define(application, ORDERS);
        define(library, annotation("java:comp/env/jdbc/orders", Map.of("url", "jdbc:h2:mem:s3cret-url"), Map.of()));
        var configuration = TestContexts.config();

        String message = assertThrows(IllegalStateException.class, () -> extension.configure(configuration)).getMessage();

        assertTrue(message.contains("java:app/jdbc/orders") && message.contains("java:comp/env/jdbc/orders"), message);
        assertFalse(message.contains(PASSWORD) || message.contains("s3cret-url"), message);
    }

    /** A descriptor's data source replaces the annotation of the same pool, even under another name. */
    @Test
    void aDeclaredDataSourceReplacesTheAnnotationOfTheSamePool() {
        Map<String, PoolDefinition> pools = DefinedDataSources.byPool(List.of(
                annotation("java:app/jdbc/orders", Map.of("url", "jdbc:h2:mem:annotated", "user", "sa"), Map.of()),
                new ResourceDefinition("datasource", "java:comp/env/jdbc/orders", "<data-source>",
                        Map.of("url", "jdbc:h2:mem:declared"), Map.of())));

        assertEquals(Set.of(POOL), pools.keySet());
        PoolDefinition pool = pools.get(POOL);
        assertEquals("jdbc:h2:mem:declared", pool.settings().get("url"));
        assertFalse(pool.settings().containsKey("username"), pool.toString());
    }

    @Test
    void noSecretIsShown() throws IOException {
        define(application, annotation("java:app/jdbc/orders",
                Map.of("url", "jdbc:postgresql://u:s3cret-url@db/o"),
                Map.of("password", PASSWORD, "sslpassword", PROPERTY)));
        configured();
        extension.beforeStart(new VaubanCustomizer());

        RecordedSection section = report();
        String shown = section.rows() + " " + section.summary() + section.anomalies()
                + DefinedDataSources.byPool(ResourceDefinitions.of("datasource", deployment));
        for (String secret : List.of(PASSWORD, PROPERTY, "s3cret-url")) {
            assertFalse(shown.contains(secret), shown);
        }
        assertTrue(shown.contains("java:app/jdbc/orders"), shown);
    }

    /** The driver takes its properties after the user and the password: the configured ones must win. */
    @Test
    void theCredentialsAmongThePropertiesAreTheCredentials() throws IOException {
        define(application, annotation("java:app/jdbc/orders", Map.of("url", "jdbc:h2:mem:o"),
                Map.of("user", "sa", "password", PASSWORD, "MODE", "PostgreSQL")));

        PoolConfig config = configured();
        assertEquals("sa", config.username());
        assertEquals(PASSWORD, config.password());
        assertEquals(Map.of("MODE", "PostgreSQL"), config.driverProperties());

        config = configured("vidocq.pool.jdbc/orders.password", "other");
        assertEquals("other", config.password());
        assertEquals(Map.of("MODE", "PostgreSQL"), config.driverProperties());
    }

    /** One configured bound moves the other one of the definition. */
    @Test
    void aConfiguredBoundWinsOverTheOtherBoundOfTheDefinition() throws IOException {
        define(application, annotation("java:app/jdbc/orders",
                Map.of("url", "jdbc:h2:mem:o", "minPoolSize", "20", "maxPoolSize", "30", "maxIdleTime", "3600"),
                Map.of()));

        PoolConfig config = configured("vidocq.pool.jdbc/orders.maxSize", "5",
                "vidocq.pool.jdbc/orders.maxLifetime", "PT20M");
        assertEquals(5, config.minIdle());
        assertEquals(5, config.maxSize());
        assertEquals(Duration.ofMinutes(20), config.idleTimeout());

        config = configured("vidocq.pool.jdbc/orders.minIdle", "40");
        assertEquals(40, config.minIdle());
        assertEquals(40, config.maxSize());
    }

    @Test
    void aDefinitionThePoolRefusesIsNamed() throws IOException {
        define(application, annotation("java:app/jdbc/orders",
                Map.of("url", "jdbc:h2:mem:o", "minPoolSize", "9", "maxPoolSize", "3"), Map.of()));
        var configuration = TestContexts.config();

        String message = assertThrows(IllegalArgumentException.class, () -> extension.configure(configuration))
                .getMessage();

        assertTrue(message.contains("java:app/jdbc/orders") && message.contains("minIdle"), message);
    }

    @Test
    void aListTheBuildDidNotWriteSoAsksForABuild() throws IOException {
        var configuration = TestContexts.config();
        Path file = application.resolve(ResourceDefinitionFile.path("datasource"));
        Files.createDirectories(file.getParent());
        for (String content : List.of(
                "nodot=x\n",
                "0.type=datasource\n0.name=java:app/a\n0.origin=@DataSourceDefinition\n",
                "0.type=datasource\n0.name=java:app/a\n0.origin=@DataSourceDefinition\n0.maxPoolSize=many\nend=1\n")) {
            Files.writeString(file, content);

            String message = assertThrows(IllegalStateException.class, () -> extension.configure(configuration))
                    .getMessage();
            assertTrue(message.contains(ResourceDefinitionFile.path("datasource")) && message.contains("build"),
                    message);
        }
    }

    /** A well formed file whose setting is not a number: the definition is named, its value never shown. */
    @Test
    void aSettingThatIsNotANumberAsksForABuild() throws IOException {
        var configuration = TestContexts.config();
        Path file = application.resolve(ResourceDefinitionFile.path("datasource"));
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                0.type=datasource
                0.name=java:app/a
                0.origin=@DataSourceDefinition
                0.setting.maxPoolSize=many
                end=1
                """);

        String message = assertThrows(IllegalStateException.class, () -> extension.configure(configuration))
                .getMessage();

        assertTrue(message.contains("java:app/a") && message.contains("build"), message);
        assertFalse(message.contains("many"), message);
    }
}
