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
package io.vidocq.runtime.extensions.jakartaee.web.noether.persistence;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.noether.jpa.core.spi.TransactionIntegration;
import io.vidocq.runtime.extensions.jakartaee.web.noether.persistence.VidocqPersistenceUnitBootstrapTest.Beans;
import io.vidocq.runtime.extensions.jakartaee.web.noether.persistence.VidocqPersistenceUnitBootstrapTest.Manager;
import io.vidocq.runtime.extensions.jakartaee.web.noether.persistence.VidocqPersistenceUnitBootstrapTest.Pool;
import io.vidocq.runtime.extensions.jakartaee.web.noether.persistence.VidocqPersistenceUnitBootstrapTest.Registry;
import jakarta.persistence.PersistenceException;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261204-64: a TABLE generator allocates its identifiers on a second connection, which a Vidocq pool of one
 * connection never has. The unit is refused when the application starts, as with a pool of Noether's own.
 */
class PoolOfOneConnectionTest {

    private static final String URL = "jdbc:h2:mem:tickets";
    private static final TransactionIntegration BRIDGE = (synchronization, connections, completion) -> {
        throw new UnsupportedOperationException("a stand-in: the unit never opens an entity manager");
    };

    private final NoetherPersistenceExtension extension = new NoetherPersistenceExtension();

    @AfterEach
    void stop() {
        extension.onStop();
    }

    @Test
    void a_table_generator_on_a_default_pool_of_one_connection_is_refused() {
        assertRefused("tickets", Map.of("vidocq.pool.url", URL, "vidocq.pool.maxSize", "1"), "vidocq.pool.maxSize");
    }

    @Test
    void a_table_generator_on_a_named_pool_of_one_connection_is_refused() {
        assertRefused("tickets-named", Map.of("vidocq.pool.desk.url", URL, "vidocq.pool.desk.maxSize", "1",
                "vidocq.pool.url", URL), "vidocq.pool.desk.maxSize");
    }

    @Test
    void a_jta_unit_that_allocates_on_the_pool_of_its_transactions_is_refused() {
        assertRefused("tickets-jta", Map.of("vidocq.pool.url", URL, "vidocq.pool.maxSize", "1"), "vidocq.pool.maxSize");
    }

    @Test
    void a_jta_unit_that_allocates_on_another_pool_needs_one_connection_of_each() {
        assertStarts("tickets-apart", Map.of("vidocq.pool.url", URL, "vidocq.pool.maxSize", "1",
                "vidocq.pool.desk.url", URL, "vidocq.pool.desk.maxSize", "1"));
    }

    @Test
    void two_connections_the_default_size_or_a_pool_of_the_application_are_accepted() {
        assertStarts("tickets", Map.of("vidocq.pool.url", URL, "vidocq.pool.maxSize", "2"));
        assertStarts("tickets", Map.of("vidocq.pool.url", URL));
        assertStarts("tickets", Map.of("vidocq.pool.maxSize", "1")); // no Vidocq pool: the key says nothing of this one
    }

    private void assertRefused(String unit, Map<String, String> keys, String setting) {
        extension.configure(configuration(keys));
        VidocqPersistenceUnitBootstrap bootstrap = bootstrap();

        PersistenceException refused = assertThrows(PersistenceException.class, () -> bootstrap.create(unit, BRIDGE));

        assertTrue(refused.getMessage().contains(setting + "=1, but a TABLE identifier generator needs at least 2"),
                refused.getMessage());
        assertTrue(refused.getMessage().endsWith("Set " + setting + " to 2 or more."), refused.getMessage());
    }

    private void assertStarts(String unit, Map<String, String> keys) {
        extension.configure(configuration(keys));
        VidocqPersistenceUnitBootstrap bootstrap = bootstrap();

        assertDoesNotThrow(() -> bootstrap.create(unit, BRIDGE)).close();
    }

    private static VidocqPersistenceUnitBootstrap bootstrap() {
        return new VidocqPersistenceUnitBootstrap(new Beans<>(new Pool()), new Beans<>(new Manager()),
                new Beans<>(new Registry()));
    }

    private static io.vidocq.runtime.spi.config.VidocqConfig configuration(Map<String, String> keys) {
        return new io.vidocq.runtime.spi.config.VidocqConfig() {
            @Override public <T> java.util.Optional<T> getValue(String key, Class<T> type) {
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
                return Optional.ofNullable(keys.get(key));
            }

            @Override
            public Iterable<String> getPropertyNames() {
                return keys.keySet();
            }
        };
    }
}
