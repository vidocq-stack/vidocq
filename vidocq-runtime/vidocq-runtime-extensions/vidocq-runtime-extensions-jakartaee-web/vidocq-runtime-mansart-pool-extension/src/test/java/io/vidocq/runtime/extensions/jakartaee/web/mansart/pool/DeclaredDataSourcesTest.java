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

import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.vauban.core.container.VaubanContainerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A named pool whose URL is in an environment variable only (BUG-20261204-53). A configuration answers
 * {@code vidocq.pool.audit.url} with {@code VIDOCQ_POOL_AUDIT_URL}, but lists that variable under its own name, which
 * does not say the name of the pool: the pool is found by the names the build declared.
 */
class DeclaredDataSourcesTest {

    /** A configuration of environment variables: each key is read by its variable, and only variables are listed. */
    private record Environment(Map<String, String> variables) implements VidocqConfig {
        @Override public <T> Optional<T> getValue(String key, Class<T> type) {
            return getValue(key).map(type::cast);
        }
        @Override public <T> java.util.List<T> getValues(String key, Class<T> elementType) {
            return java.util.List.of();
        }
        @Override public Iterable<io.vidocq.runtime.spi.config.ConfigSource> getConfigSources() {
            return java.util.List.of();
        }

        @Override
        public Optional<String> getValue(String key) {
            return Optional.ofNullable(
                    variables.get(key.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT)));
        }

        @Override
        public Iterable<String> getPropertyNames() {
            return variables.keySet();
        }
    }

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

    @Test
    void aDeclaredPoolIsOpenedWithTheUrlOfItsEnvironmentVariable() throws Exception {
        declare(application, "audit");
        extension.configure(new Environment(Map.of("VIDOCQ_POOL_AUDIT_URL", "jdbc:h2:mem:declared-audit",
                "VIDOCQ_POOL_AUDIT_MAXSIZE", "3")));

        assertEquals(Set.of("audit"), extension.namedConfigs().keySet());
        assertEquals(3, extension.namedConfigs().get("audit").maxSize());
        extension.beforeStart(new VaubanContainerBuilder());
        assertAnswers("audit");
    }

    @Test
    void everyModuleOfTheDeploymentDeclaresItsOwn() throws IOException {
        declare(application, "# the names of the application", "", "audit");
        declare(library, "orderLines");
        extension.configure(new Environment(Map.of("VIDOCQ_POOL_AUDIT_URL", "jdbc:h2:mem:declared-a",
                "VIDOCQ_POOL_ORDERLINES_URL", "jdbc:h2:mem:declared-b")));

        assertEquals(Set.of("audit", "orderLines"), extension.namedConfigs().keySet());
    }

    /** What exists is still decided by the configuration: a declared pool without a URL fails at its first use only. */
    @Test
    void aDeclaredPoolWithoutAUrlIsNotOpened() throws IOException {
        declare(application, "audit", "orders");
        extension.configure(new Environment(Map.of("VIDOCQ_POOL_ORDERS_URL", "jdbc:h2:mem:declared-orders")));

        assertEquals(Set.of("orders"), extension.namedConfigs().keySet());
    }

    /** A variable nothing declares opens no pool: no bean would serve it, and its name cannot be told. */
    @Test
    void aVariableAloneDeclaresNothing() {
        extension.configure(new Environment(Map.of("VIDOCQ_POOL_AUDIT_URL", "jdbc:h2:mem:undeclared")));

        assertEquals(Set.of(), extension.namedConfigs().keySet());
    }

    @Test
    void aRestoredPoolReadsItsEnvironmentVariableAgain() throws Exception {
        declare(application, "audit");
        var variables = new HashMap<>(Map.of("VIDOCQ_POOL_AUDIT_URL", "jdbc:h2:mem:declared-before"));
        extension.configure(new Environment(variables));
        extension.beforeStart(new VaubanContainerBuilder());
        extension.suspend();
        variables.put("VIDOCQ_POOL_AUDIT_URL", "jdbc:h2:mem:declared-after");
        extension.resume();

        assertEquals("jdbc:h2:mem:declared-after", extension.namedConfigs().get("audit").jdbcUrl());
        assertAnswers("audit");
    }

    @Test
    void listsThatCannotBeReadStopNoBoot() {
        var unreadable = new ClassLoader(before) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                throw new IOException("the jar is gone");
            }
        };

        assertEquals(Set.of(), DeclaredDataSources.names(unreadable));
    }

    private static void assertAnswers(String name) throws SQLException {
        try (var connection = NamedDataSourceRegistry.require(name).getConnection()) {
            assertTrue(connection.isValid(1));
        }
    }

    /** What vidocq-runtime-mansart-pool-datasources-codegen writes when it compiles a module. */
    private static void declare(Path module, String... lines) throws IOException {
        Path list = module.resolve("META-INF/vidocq/datasources.list");
        Files.createDirectories(list.getParent());
        Files.write(list, List.of(lines));
    }
}
