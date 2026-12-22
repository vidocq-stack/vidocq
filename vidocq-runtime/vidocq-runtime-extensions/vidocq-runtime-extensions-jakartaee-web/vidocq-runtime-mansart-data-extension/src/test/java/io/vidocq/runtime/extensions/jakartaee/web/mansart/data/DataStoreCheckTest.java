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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.data;

import jakarta.enterprise.inject.spi.BeanManager;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqConfiguration;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.vauban.core.container.VaubanContainer;
import jakarta.data.repository.Repository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import jakarta.inject.Qualifier;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The check at start asks the databases the repositories use: the default one, or the named ones when every repository
 * names its own. It asked the default one always, so an application with named pools only never started
 * (BUG-20261204-52).
 */
class DataStoreCheckTest {

    private static final String DEFAULT = "default";
    private static final String AUDIT = "audit";
    private static final String UNSET = "set vidocq.pool.url";

    /** The stores the check opened a connection of, in order. */
    private static final List<String> OPENED = new ArrayList<>();
    /** Why a store has no connection to give, by its name: none for a store that answers. */
    private static final Map<String, Exception> DOWN = new HashMap<>();

    /** What a generated datasource holder carries, so that a named datasource is not the default one too. */
    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    @interface Managed {
    }

    /** The bean the pool extension always has: without a URL, it fails when it is asked for a connection. */
    @Singleton
    static class DefaultStore extends Store {
        DefaultStore() {
            super(DEFAULT);
        }
    }

    @Singleton
    @Managed
    @Named(AUDIT)
    static class AuditStore extends Store implements DataSource {
        AuditStore() {
            super(AUDIT);
        }
    }

    @Repository
    interface Books {
    }

    @Repository(dataStore = AUDIT)
    interface AuditEntries {
    }

    @Repository(dataStore = "java:comp/env/jdbc/orders")
    interface Orders {
    }

    @Repository(dataStore = "nowhere")
    interface Nowhere {
    }

    @ApplicationScoped
    static class BooksImpl implements Books {
    }

    @ApplicationScoped
    static class AuditEntriesImpl implements AuditEntries {
    }

    @ApplicationScoped
    static class OrdersImpl implements Orders {
    }

    @ApplicationScoped
    static class NowhereImpl implements Nowhere {
    }

    private final MansartDataIntegrationExtension extension = new MansartDataIntegrationExtension();
    private final Map<String, String> settings = new HashMap<>();

    @BeforeEach
    void reset() {
        OPENED.clear();
        DOWN.clear();
    }

    @AfterEach
    void stop() {
        extension.onStop();
    }

    @Test
    void anApplicationWithNamedPoolsOnlyStarts() {
        DOWN.put(DEFAULT, new IllegalStateException(UNSET));

        start(DefaultStore.class, AuditStore.class, AuditEntriesImpl.class);

        assertEquals(List.of(AUDIT), List.copyOf(OPENED));
    }

    @Test
    void aNamedPoolThatDoesNotAnswerFailsTheStartWithItsName() {
        DOWN.put(AUDIT, new SQLException("connection refused"));

        var failure = assertThrows(IllegalStateException.class,
                () -> start(DefaultStore.class, AuditStore.class, AuditEntriesImpl.class));

        assertEquals("Mansart Data: cannot reach the DataSource of @Repository(dataStore = \"audit\") on boot",
                failure.getMessage());
    }

    /** As before: an application that uses the default datasource has that one checked, and no other. */
    @Test
    void theDefaultPoolIsCheckedWhenARepositoryUsesIt() {
        start(DefaultStore.class, AuditStore.class, AuditEntriesImpl.class, BooksImpl.class);

        assertEquals(List.of(DEFAULT), List.copyOf(OPENED));
    }

    @Test
    void aRepositoryOfADefaultPoolWithoutAUrlFailsTheStart() {
        DOWN.put(DEFAULT, new IllegalStateException(UNSET));

        var failure = assertThrows(IllegalStateException.class,
                () -> start(DefaultStore.class, AuditStore.class, AuditEntriesImpl.class, BooksImpl.class));

        assertEquals(UNSET, failure.getMessage());
    }

    @Test
    void theDefaultPoolIsCheckedBeforeTheFirstRepositoryIsWritten() {
        DOWN.put(DEFAULT, new IllegalStateException(UNSET));

        assertThrows(IllegalStateException.class, () -> start(DefaultStore.class));
    }

    @Test
    void namedPoolsAloneStartBeforeTheFirstRepositoryIsWritten() {
        DOWN.put(DEFAULT, new IllegalStateException(UNSET));

        start(DefaultStore.class, AuditStore.class);

        assertEquals(List.of(), List.copyOf(OPENED));
    }

    @Test
    void aDefaultPoolWithAUrlIsCheckedNextToNamedPoolsWithoutARepository() {
        settings.put("vidocq.pool.url", "jdbc:h2:mem:default");

        start(DefaultStore.class, AuditStore.class);

        assertEquals(List.of(DEFAULT), List.copyOf(OPENED));
    }

    /** A JNDI name may be bound after this extension starts, and a missing bean has a message of its own at its use. */
    @Test
    void aStoreTheContainerDoesNotKnowIsNotChecked() {
        start(DefaultStore.class, OrdersImpl.class, NowhereImpl.class);

        assertEquals(List.of(), List.copyOf(OPENED));
    }

    @Test
    void nothingIsCheckedWhenTheApplicationTurnsItOff() {
        settings.put("vidocq.data.checkOnStart", "false");

        start(DefaultStore.class, AuditStore.class, AuditEntriesImpl.class, BooksImpl.class);

        assertEquals(List.of(), List.copyOf(OPENED));
    }

    private void start(Class<?>... beans) {
        var builder = VaubanContainer.builder().lookup(MethodHandles.lookup());
        for (Class<?> bean : beans) {
            builder.addBeanClass(bean);
        }
        try (var container = builder.build()) {
            extension.onStart(new Started(container, new Settings(settings)));
        }
    }

    private record Started(VaubanContainer container, VidocqConfig config) implements ExtensionContext {

        @Override
        public BeanManager beanManager() {
            return container.getBeanManager();
        }

        @Override
        public VidocqConfiguration configuration() {
            return config::getValue;
        }
    }

    private record Settings(Map<String, String> values) implements VidocqConfig {

        @Override
        public Optional<String> getValue(String key) {
            return Optional.ofNullable(values.get(key));
        }

        @Override
        public <T> Optional<T> getValue(String key, Class<T> type) {
            return getValue(key).map(value -> type.cast(type == Boolean.class ? Boolean.valueOf(value) : value));
        }

        @Override
        public <T> List<T> getValues(String key, Class<T> elementType) {
            return List.of();
        }

        @Override
        public Iterable<String> getPropertyNames() {
            return values.keySet();
        }

        @Override
        public Iterable<ConfigSource> getConfigSources() {
            return List.of();
        }
    }

    /** A datasource that records it was asked for a connection of an H2 database. */
    abstract static class Store implements DataSource {

        private final String name;

        Store(String name) {
            this.name = name;
        }

        @Override
        public Connection getConnection() throws SQLException {
            switch (DOWN.get(name)) {
                case SQLException down -> throw down;
                case RuntimeException down -> throw down;
                case null, default -> OPENED.add(name);
            }
            var metaData = answering(DatabaseMetaData.class, Map.of("getDatabaseProductName", "H2"));
            return answering(Connection.class, Map.of("isValid", true, "getMetaData", metaData));
        }

        private static <T> T answering(Class<T> type, Map<String, Object> answers) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                    (proxy, method, args) -> answers.get(method.getName())));
        }

        @Override public Connection getConnection(String user, String password) throws SQLException { return getConnection(); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { /* no log */ }
        @Override public void setLoginTimeout(int seconds) { /* no login */ }
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() { return Logger.getGlobal(); }
        @Override public <T> T unwrap(Class<T> type) { return null; }
        @Override public boolean isWrapperFor(Class<?> type) { return false; }
    }
}
