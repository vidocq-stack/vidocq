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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

import io.vidocq.mansart.pool.PoolConfig;
import io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.TestContexts.ReportContext;
import io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.TestContexts.StartContext;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.resource.ResourceDefinition;
import io.vidocq.runtime.spi.resource.ResourceDefinitionFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pools another extension declares, such as the {@code <data-source>}s of web.xml: under the configuration. */
class ResourceDeclarationsTest {

    private static final String POOL = "jdbc/orders";
    private static final String NAME = "java:app/jdbc/orders";
    private static final String ELEMENT = "<data-source>";
    private static final String PASSWORD = "pw-0rders-2";
    private static final ResourceDefinition ORDERS = declaration(NAME, Map.of("url",
            "jdbc:h2:mem:declared-orders", "user", "sa", "password", PASSWORD, "maxPoolSize", "4"));

    @TempDir
    private Path application;

    private final List<ResourceDefinition> declared = new ArrayList<>();
    private final MansartPoolExtension extension = new MansartPoolExtension(() -> List.of(loader -> {
        assertSame(Thread.currentThread().getContextClassLoader(), loader);
        return declared;
    }));
    private final ClassLoader before = Thread.currentThread().getContextClassLoader();
    private URLClassLoader deployment;

    private static ResourceDefinition declaration(String name, Map<String, String> values) {
        return new ResourceDefinition("datasource", name, ELEMENT, values, Map.of("DB_CLOSE_DELAY", "-1"));
    }

    @BeforeEach
    void deploy() throws IOException {
        deployment = new URLClassLoader(new URL[] {application.toUri().toURL()}, before);
        Thread.currentThread().setContextClassLoader(deployment);
    }

    @AfterEach
    void undeploy() throws IOException {
        extension.onStop();
        Thread.currentThread().setContextClassLoader(before);
        deployment.close();
    }

    private PoolConfig configured(String... keysAndValues) {
        extension.configure(TestContexts.config(keysAndValues));
        return extension.namedConfigs().get(POOL);
    }

    private RecordedSection report() {
        RecordedSection section = new RecordedSection();
        extension.contribute(ReportContext.detailed(LaunchMode.DEV), section);
        return section;
    }

    /** The {@code @DataSourceDefinition} of the same pool, with a user the declaration does not have. */
    private void annotate() throws IOException {
        Path file = application.resolve(ResourceDefinitionFile.path("datasource"));
        Files.createDirectories(file.getParent());
        Files.writeString(file, ResourceDefinitionFile.write(List.of(new ResourceDefinition("datasource", NAME,
                "@DataSourceDefinition", Map.of("url", "jdbc:h2:mem:annotated", "user", "annotated",
                        "password", "annotated-pw", "minPoolSize", "2"), Map.of()))));
    }

    @Test
    void aDeclarationOpensItsPool() throws Exception {
        declared.add(ORDERS);
        PoolConfig config = configured();

        assertEquals("jdbc:h2:mem:declared-orders", config.jdbcUrl());
        assertEquals("sa", config.username());
        assertEquals(PASSWORD, config.password());
        assertEquals(4, config.maxSize());
        assertEquals(Map.of("DB_CLOSE_DELAY", "-1"), config.driverProperties());
        extension.beforeStart(new VaubanCustomizer());
        assertEquals("<data-source> " + NAME, report().value(POOL + " defined by"));
        extension.suspend();
        extension.resume();
        try (var connection = NamedDataSourceRegistry.require(POOL).getConnection()) {
            assertTrue(connection.isValid(1));
        }
    }

    /** The descriptor overrides the annotation; the credentials of one never go to the other. */
    @Test
    void aDeclarationReplacesTheAnnotationWhole() throws IOException {
        annotate();
        declared.add(declaration("java:comp/env/jdbc/orders", Map.of("url", "jdbc:h2:mem:declared-orders")));
        PoolConfig config = configured();

        assertEquals("jdbc:h2:mem:declared-orders", config.jdbcUrl());
        assertNull(config.username());
        assertNull(config.password());
        assertEquals(0, config.minIdle());
    }

    /** Whole even then: the URL of the annotation would come with credentials the element does not have. */
    @Test
    void aDeclarationWithoutAUrlReplacesTheAnnotationToo() throws IOException {
        annotate();
        declared.add(declaration(NAME, Map.of("user", "sa")));

        assertNull(configured());
        assertTrue(report().anomalies().toString().contains("MANSART-POOL-003"));
    }

    @Test
    void theConfigurationWins() throws IOException {
        annotate();
        declared.add(ORDERS);

        PoolConfig config = configured("vidocq.pool.jdbc/orders.password", "other");
        assertEquals("jdbc:h2:mem:declared-orders", config.jdbcUrl());
        assertEquals("other", config.password());

        config = configured("vidocq.pool.jdbc/orders.url", "jdbc:h2:mem:configured");
        assertEquals("jdbc:h2:mem:configured", config.jdbcUrl());
        assertNull(config.username());
        assertNull(config.password());
    }

    @Test
    void twoDeclarationsOfOnePoolRefuseTheStart() {
        declared.add(ORDERS);
        declared.add(declaration("java:global/jdbc/orders", Map.of("url", "jdbc:h2:mem:s3cret-url")));
        var configuration = TestContexts.config();

        String message = assertThrows(IllegalStateException.class, () -> extension.configure(configuration)).getMessage();

        assertTrue(message.contains(ELEMENT) && message.contains(NAME) && message.contains("java:global/jdbc/orders"),
                message);
        assertFalse(message.contains(PASSWORD) || message.contains("s3cret-url"), message);
    }

    @Test
    void aDeclarationThePoolCannotUseIsNamed() {
        declared.add(declaration(NAME, Map.of("user", "sa")));
        assertNull(configured());
        String anomalies = report().anomalies().toString();
        assertTrue(anomalies.contains("MANSART-POOL-003") && anomalies.contains(ELEMENT + " " + NAME), anomalies);

        declared.set(0, declaration(NAME, Map.of("url", "jdbc:h2:mem:o", "minPoolSize", "9", "maxPoolSize", "3")));
        var configuration = TestContexts.config();
        String message = assertThrows(IllegalArgumentException.class, () -> extension.configure(configuration))
                .getMessage();
        assertTrue(message.contains(ELEMENT + " " + NAME), message);
    }

    /** The descriptor changed after the build: its url is there already, only its bean is missing. */
    @Test
    void aDeclaredPoolWithoutItsBeanAdvisesToBuildAgain() {
        declared.add(ORDERS);
        configured();
        extension.beforeStart(new VaubanCustomizer());

        extension.onStart(StartContext.withNamedBeans());

        String anomalies = report().anomalies().toString();
        assertTrue(anomalies.contains("MANSART-POOL-002") && anomalies.contains("Build the module that has " + ELEMENT + " " + NAME)
                && anomalies.contains("mvn clean") && anomalies.contains("@VidocqDataSources(\"" + POOL + "\")"), anomalies);
        assertFalse(anomalies.contains(POOL + ".url") || anomalies.contains(PASSWORD), anomalies);
    }

    @Test
    void aDeclarationShowsNoValue() {
        assertFalse(ORDERS.toString().contains(PASSWORD) || ORDERS.toString().contains("jdbc:h2"), ORDERS.toString());
        assertTrue(ORDERS.toString().contains(NAME), ORDERS.toString());
    }
}
