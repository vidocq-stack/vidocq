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
package io.vidocq.jakartaee.noether.jpa.core.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.vidocq.jakartaee.noether.jpa.core.bootstrap.Definitions;
import io.vidocq.jakartaee.noether.jpa.core.bootstrap.UnitSettings;
import io.vidocq.jakartaee.noether.jpa.core.session.CountingDataSource;
import io.vidocq.jakartaee.noether.jpa.core.spi.ConnectionLimit;
import io.vidocq.jakartaee.noether.jpa.core.spi.ConnectionPool;
import io.vidocq.jakartaee.noether.jpa.core.spi.ConnectionPoolFactory;
import io.vidocq.jakartaee.noether.jpa.core.spi.ConnectionPoolSettings;
import jakarta.persistence.PersistenceConfiguration;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.PersistenceUnitTransactionType;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The connections of a unit configured by {@code jakarta.persistence.jdbc.*} (§8.2.1.9): pooled when a
 * {@link ConnectionPoolFactory} is found (decision D7, {@code noether-jpa-pool-mansart}), one per transaction otherwise.
 */
class ConnectionSourcesTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final Supplier<Optional<ConnectionPoolFactory>> NOT_LOOKED_UP = () -> {
        throw new AssertionError("the connection pool factory was looked up");
    };

    private static UnitSettings unit(Map<String, String> properties) {
        PersistenceConfiguration configuration = new PersistenceConfiguration("connections")
            .property(PersistenceConfiguration.JDBC_URL, "jdbc:h2:mem:connections-" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1");
        properties.forEach(configuration::property);
        return UnitSettings.of(Definitions.from(configuration, loader()), Map.of(), Map.of());
    }

    private static ClassLoader loader() {
        return ConnectionSourcesTest.class.getClassLoader();
    }

    private static Object session(Connection connection) throws SQLException {
        try (Statement query = connection.createStatement(); ResultSet session = query.executeQuery("select session_id()")) {
            session.next();
            return session.getObject(1);
        }
    }

    @Test
    void noConnectionPoolFactoryIsVisibleToTheCoreAlone() {
        assertThat(ConnectionPools.find(loader())).isEmpty();
    }

    @Test
    void withoutAConnectionPoolFactoryEachAcquisitionOpensItsOwnConnection() throws SQLException {
        ConnectionSource source = ConnectionSources.of(unit(Map.of()), loader());
        Object first;
        try (Connection connection = source.acquire()) {
            first = session(connection);
        }
        try (Connection connection = source.acquire()) {
            assertThat(session(connection)).isNotEqualTo(first);
        }
    }

    @Test
    void theConnectionPoolFactoryReceivesTheConnectionAndPoolSettingsOfTheUnit() {
        RecordingPools pools = new RecordingPools();
        UnitSettings unit = unit(Map.of(PersistenceConfiguration.JDBC_USER, "sa", PersistenceConfiguration.JDBC_PASSWORD, "secret",
            ConnectionSources.POOL_MAX_SIZE, " 4 ", ConnectionSources.POOL_MIN_IDLE, "1", ConnectionSources.POOL_ACQUIRE_TIMEOUT, "PT0.2S"));
        ConnectionSources.of(unit, loader(), pools::found);
        ConnectionPoolSettings settings = pools.settings;
        assertThat(settings.url()).isEqualTo(unit.string(UnitSettings.JDBC_URL));
        assertThat(settings.user()).isEqualTo("sa");
        assertThat(settings.password()).isEqualTo("secret");
        assertThat(settings.maxSize()).isEqualTo(4);
        assertThat(settings.minIdle()).isEqualTo(1);
        assertThat(settings.acquireTimeout()).isEqualTo(Duration.ofMillis(200));
        assertThat(settings.toString()).doesNotContain("secret");
    }

    @Test
    void anUnsetPoolSettingIsLeftToThePool() {
        RecordingPools pools = new RecordingPools();
        ConnectionSources.of(unit(Map.of()), loader(), pools::found);
        assertThat(pools.settings.maxSize()).isNull();
        assertThat(pools.settings.minIdle()).isNull();
        assertThat(pools.settings.acquireTimeout()).isNull();
    }

    @Test
    void aPoolReportsTheMaxSizeTheUnitSets() { // BUG-20261018-04: checked against the TABLE generators of the unit
        ConnectionSource source = ConnectionSources.of(unit(Map.of(ConnectionSources.POOL_MAX_SIZE, " 3 ")), loader(),
            new RecordingPools()::found);
        assertThat(source.limit()).contains(new ConnectionLimit(3, ConnectionSources.POOL_MAX_SIZE));
    }

    @Test
    void theMaxSizeIsUnknownWithoutAPoolOrWithThePoolDefault() {
        Map<String, String> oneConnection = Map.of(ConnectionSources.POOL_MAX_SIZE, "1");
        assertThat(ConnectionSources.of(unit(Map.of()), loader(), new RecordingPools()::found).limit())
            .as("the pool's own default").isEmpty();
        assertThat(ConnectionSources.of(unit(oneConnection), loader()).limit())
            .as("no connection pool factory: one connection per transaction").isEmpty();
        assertThat(ConnectionSources.of(unit(Map.of(ConnectionSources.POOL_MAX_SIZE, "1", ConnectionSources.POOL, "false")),
            loader(), NOT_LOOKED_UP).limit()).as("pooling turned off").isEmpty();
        DataSource dataSource = new CountingDataSource("jdbc:h2:mem:connections-unsized;DB_CLOSE_DELAY=-1");
        UnitSettings application = UnitSettings.of(Definitions.from(new PersistenceConfiguration("unsized")
            .property(ConnectionSources.POOL_MAX_SIZE, "1"), loader()), Map.of(), Map.of(Definitions.NON_JTA_DATA_SOURCE, dataSource));
        assertThat(ConnectionSources.of(application, loader(), NOT_LOOKED_UP).limit()).as("a DataSource of the application")
            .isEmpty();
    }

    @Test
    void theSupplierOfADataSourceMaySayHowManyConnectionsItHas() throws SQLException { // BUG-20261204-64
        ConnectionLimit limit = new ConnectionLimit(1, "vidocq.pool.maxSize");
        UnitSettings container = UnitSettings.of(Definitions.from(new PersistenceConfiguration("sized"), loader()), Map.of(),
            Map.of(Definitions.NON_JTA_DATA_SOURCE, new CountingDataSource("jdbc:h2:mem:connections-sized"),
                ConnectionLimit.PROPERTY, limit));

        ConnectionSource source = ConnectionSources.of(container, loader(), NOT_LOOKED_UP);

        assertThat(source.limit()).contains(limit);
        try (Connection connection = source.acquire()) {
            assertThat(connection.isValid(1)).isTrue();
        }
    }

    @Test
    void theConnectionsComeFromThePoolWhichClosesWithTheSource() throws SQLException {
        RecordingPools pools = new RecordingPools();
        ConnectionSource source = ConnectionSources.of(unit(Map.of()), loader(), pools::found);
        try (Connection connection = source.acquire()) {
            assertThat(connection.isValid(1)).isTrue();
        }
        assertThat(pools.acquired).hasValue(1);
        assertThat(pools.closed).isFalse();
        source.close();
        assertThat(pools.closed).isTrue();
    }

    @Test
    void poolingTurnedOffLooksUpNoConnectionPoolFactory() throws SQLException {
        ConnectionSource source = ConnectionSources.of(unit(Map.of(ConnectionSources.POOL, " FALSE ")), loader(), NOT_LOOKED_UP);
        try (Connection connection = source.acquire()) {
            assertThat(connection.isValid(1)).isTrue();
        }
    }

    /**
     * BUG-20261204-63: {@code DriverManager} does not serve a driver that only the application's class loader provides,
     * as under Vidocq, where Noether is in the layer of the runtime and the driver with the application.
     */
    @Test
    void theDriverTheApplicationProvidesServesTheUrlWithoutBeingNamed(@TempDir Path application) throws Exception {
        Path services = Files.createDirectories(application.resolve("META-INF/services"));
        Files.writeString(services.resolve("java.sql.Driver"),
            "io.vidocq.jakartaee.noether.jpa.core.jdbc.NoSuchDriver\n" + ApplicationDriver.class.getName() + "\n");
        String driver = ApplicationDriver.class.getName().replace('.', '/') + ".class";
        Files.createDirectories(application.resolve(driver).getParent());
        try (InputStream bytes = ApplicationDriver.class.getResourceAsStream("/" + driver)) {
            Files.copy(bytes, application.resolve(driver));
        }
        UnitSettings unit = unit(Map.of(PersistenceConfiguration.JDBC_URL, ApplicationDriver.URL,
            PersistenceConfiguration.JDBC_USER, "sa"));
        try (URLClassLoader provided = new URLClassLoader(new URL[] {application.toUri().toURL()}, new WithoutNoether())) {
            ConnectionSource source = ConnectionSources.of(unit, provided);
            try (Connection connection = source.acquire()) {
                assertThat(connection.getMetaData().getUserName()).isEqualTo("SA");
            }
        }
        ConnectionSource elsewhere = ConnectionSources.of(unit, loader());
        assertThatThrownBy(elsewhere::acquire).isInstanceOf(SQLException.class).hasMessageContaining("No suitable driver");
    }

    /** What the application's own loader inherits: it defines {@link ApplicationDriver} itself, outside Noether's module. */
    private static final class WithoutNoether extends ClassLoader {
        WithoutNoether() {
            super(null);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.startsWith("io.vidocq.")) {
                throw new ClassNotFoundException(name);
            }
            return loader().loadClass(name);
        }
    }

    /** A driver {@code DriverManager} does not know: it never registers itself, and serves a URL of its own. */
    public static final class ApplicationDriver implements Driver {
        static final String URL = "jdbc:application:orders";

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            return acceptsURL(url) ? new org.h2.Driver().connect("jdbc:h2:mem:application-driver", info) : null;
        }

        @Override
        public boolean acceptsURL(String url) {
            return url.equals(URL);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger(ApplicationDriver.class.getName());
        }
    }

    /** A unit without a JDBC URL, which names the data sources given, and gets {@code overrides}. */
    private static UnitSettings named(PersistenceUnitTransactionType type, String jtaName, String nonJtaName,
            Map<String, Object> overrides) {
        PersistenceConfiguration configuration = new PersistenceConfiguration("orders").transactionType(type);
        if (jtaName != null) {
            configuration.jtaDataSource(jtaName);
        }
        if (nonJtaName != null) {
            configuration.nonJtaDataSource(nonJtaName);
        }
        return UnitSettings.of(Definitions.from(configuration, loader()), Map.of(), overrides);
    }

    @Test
    void aJtaUnitWhoseDataSourceNameWasNotResolvedIsRefusedNamingItAndTheJtaKey() { // Vidocq/vidocq#676
        ConnectionSource source = ConnectionSources.of(
            named(PersistenceUnitTransactionType.JTA, "jdbc/orders", "jdbc/raw", Map.of()), loader(), NOT_LOOKED_UP);

        assertThatThrownBy(source::acquire).isInstanceOf(SQLException.class)
            .hasMessage("Persistence unit orders names the data source 'jdbc/orders', which JNDI binds to no "
                + "javax.sql.DataSource, as written or under java:comp/env: bind it, or pass the javax.sql.DataSource "
                + "object as jakarta.persistence.jtaDataSource");
    }

    @Test
    void aResourceLocalUnitWhoseDataSourceNameWasNotResolvedIsRefusedNamingItAndTheNonJtaKey() {
        ConnectionSource declared = ConnectionSources.of(
            named(PersistenceUnitTransactionType.RESOURCE_LOCAL, null, "jdbc/orders", Map.of()), loader(), NOT_LOOKED_UP);
        ConnectionSource property = ConnectionSources.of(named(PersistenceUnitTransactionType.RESOURCE_LOCAL, null,
            "jdbc/orders", Map.of(Definitions.NON_JTA_DATA_SOURCE, "jdbc/elsewhere")), loader(), NOT_LOOKED_UP);

        assertThatThrownBy(declared::acquire).isInstanceOf(SQLException.class)
            .hasMessageContaining("names the data source 'jdbc/orders'")
            .hasMessageEndingWith("as jakarta.persistence.nonJtaDataSource");
        assertThatThrownBy(property::acquire).hasMessageContaining("names the data source 'jdbc/elsewhere'");
    }

    @Test
    void aUnitWithoutAnyConnectionSettingIsRefusedSayingWhatToSet() {
        ConnectionSource jta = ConnectionSources.of(
            named(PersistenceUnitTransactionType.JTA, null, null, Map.of()), loader(), NOT_LOOKED_UP);
        ConnectionSource resourceLocal = ConnectionSources.of(
            named(PersistenceUnitTransactionType.RESOURCE_LOCAL, null, null, Map.of()), loader(), NOT_LOOKED_UP);

        assertThatThrownBy(jta::acquire).isInstanceOf(SQLException.class)
            .hasMessage("Persistence unit orders has no connection: set jakarta.persistence.jdbc.url, or pass a "
                + "javax.sql.DataSource as jakarta.persistence.jtaDataSource");
        assertThatThrownBy(resourceLocal::acquire)
            .hasMessageEndingWith("or pass a javax.sql.DataSource as jakarta.persistence.nonJtaDataSource");
    }

    @Test
    void aDataSourceObjectIsUsedAsIsWithoutLookingUpAConnectionPoolFactory() throws SQLException {
        DataSource dataSource = new CountingDataSource("jdbc:h2:mem:connections-data-source;DB_CLOSE_DELAY=-1");
        PersistenceConfiguration configuration = new PersistenceConfiguration("data-source")
            .property(PersistenceConfiguration.JDBC_URL, "jdbc:h2:mem:unused");
        UnitSettings unit = UnitSettings.of(Definitions.from(configuration, loader()), Map.of(),
            Map.of(Definitions.NON_JTA_DATA_SOURCE, dataSource));
        try (Connection connection = ConnectionSources.of(unit, loader(), NOT_LOOKED_UP).acquire()) {
            assertThat(connection.isValid(1)).isTrue();
        }
    }

    @Test
    void anInvalidPoolSettingFailsTheCreationOfTheFactory() {
        RecordingPools pools = new RecordingPools();
        ClassLoader loader = loader();
        UnitSettings maxSize = unit(Map.of(ConnectionSources.POOL_MAX_SIZE, "0"));
        UnitSettings minIdle = unit(Map.of(ConnectionSources.POOL_MIN_IDLE, "some"));
        UnitSettings acquireTimeout = unit(Map.of(ConnectionSources.POOL_ACQUIRE_TIMEOUT, "soon"));
        assertThatThrownBy(() -> ConnectionSources.of(maxSize, loader, pools::found))
            .isInstanceOf(PersistenceException.class).hasMessageContaining(ConnectionSources.POOL_MAX_SIZE)
            .hasMessageContaining("maxSize must be at least 1");
        assertThatThrownBy(() -> ConnectionSources.of(minIdle, loader, pools::found))
            .isInstanceOf(PersistenceException.class).hasMessageContaining(ConnectionSources.POOL_MIN_IDLE + " must be an integer");
        assertThatThrownBy(() -> ConnectionSources.of(acquireTimeout, loader, pools::found))
            .isInstanceOf(PersistenceException.class).hasMessageContaining(ConnectionSources.POOL_ACQUIRE_TIMEOUT + " must be an ISO-8601 duration");
    }

    /**
     * BUG-20261111-04: a table generator allocates through the unit's own connections when it is resource-local, through
     * the non-JTA data source of a JTA unit, and has nowhere to allocate in a JTA unit without one.
     */
    @Test
    void tableGeneratorsAllocateThroughTheConnectionsOfAResourceLocalUnitOrTheNonJtaDataSourceOfAJtaUnit() throws SQLException {
        ConnectionSource own = () -> {
            throw new AssertionError("not acquired");
        };
        assertThat(ConnectionSources.allocations(unit(Map.of()), own)).containsSame(own);

        DataSource nonJta = new CountingDataSource("jdbc:h2:mem:allocations;DB_CLOSE_DELAY=-1");
        PersistenceConfiguration configuration = new PersistenceConfiguration("allocations")
            .property(UnitSettings.TRANSACTION_TYPE, "JTA");
        UnitSettings jta = UnitSettings.of(Definitions.from(configuration, loader()), Map.of(), Map.of());
        UnitSettings jtaWithNonJta = UnitSettings.of(Definitions.from(configuration, loader()), Map.of(),
            Map.of(Definitions.NON_JTA_DATA_SOURCE, nonJta));

        assertThat(ConnectionSources.allocations(jta, own)).isEmpty();
        ConnectionSource allocations = ConnectionSources.allocations(jtaWithNonJta, own).orElseThrow();
        try (Connection connection = allocations.acquire()) { // from the data source: own refuses
            assertThat(connection.isValid(1)).isTrue();
        }
    }

    /** A hand-written connection pool factory: it records what it is given, its pools open plain H2 connections. */
    private static final class RecordingPools implements ConnectionPoolFactory {
        private final AtomicInteger acquired = new AtomicInteger();
        private ConnectionPoolSettings settings;
        private boolean closed;

        Optional<ConnectionPoolFactory> found() {
            return Optional.of(this);
        }

        @Override
        public ConnectionPool open(ConnectionPoolSettings poolSettings) {
            if (poolSettings.maxSize() != null && poolSettings.maxSize() < 1) {
                throw new IllegalArgumentException("maxSize must be at least 1");
            }
            settings = poolSettings;
            return new ConnectionPool() {
                @Override
                public Connection getConnection() throws SQLException {
                    acquired.incrementAndGet();
                    return DriverManager.getConnection(poolSettings.url());
                }

                @Override
                public void close() {
                    closed = true;
                }
            };
        }
    }
}
