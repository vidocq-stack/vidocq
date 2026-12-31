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
import io.vidocq.jakartaee.mansart.pool.ValidationMode;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * VID-1 — exercises the lifecycle of {@link MansartPoolExtension} in isolation:
 * configure → beforeStart → onStop. The Vauban container is not booted; we just verify the
 * extension reads its config correctly, opens / closes the pool, and registers the
 * {@code DataSource} factory exactly once.
 */
class MansartPoolExtensionTest {

    private MansartPoolExtension ext = new MansartPoolExtension();

    @AfterEach
    void cleanup() {
        if (ext != null) ext.onStop();
    }

    @Test
    void noUrl_extensionStaysIdle() {
        ext.configure(MapConfig.of(Map.of()));
        assertNull(ext.poolConfig(), "extension must stay idle without vidocq.pool.url");

        VaubanContainerBuilder builder = new VaubanContainerBuilder();
        assertDoesNotThrow(() -> ext.beforeStart(new VaubanCustomizer(builder)));
        assertNull(ext.pool(), "no pool must be opened when extension is idle");
    }

    @Test
    void minimalUrlBootsPoolAndRegistersFactory() throws Exception {
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:vid-pool-min-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "vidocq.pool.username", "sa"
        )));
        PoolConfig cfg = ext.poolConfig();
        assertNotNull(cfg);
        assertEquals(10, cfg.maxSize(), "default maxSize honoured");
        assertEquals(Duration.ofSeconds(5), cfg.acquireTimeout());

        VaubanContainerBuilder builder = new VaubanContainerBuilder();
        ext.beforeStart(new VaubanCustomizer(builder));
        assertNotNull(ext.pool(), "pool must be opened");

        // Round-trip a query through the registered DataSource to prove it actually works.
        try (Connection c = ext.pool().getConnection();
             var s = c.createStatement();
             var rs = s.executeQuery("SELECT 1")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    /**
     * The holder is created by the factory the extension registers, a plain {@code new}: without one, Vauban creates a
     * class added by {@code addBeanClass} through its constructor, by reflection.
     */
    @Test
    void theHolderIsCreatedByItsFactoryNotByReflection() throws Exception {
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:vid-pool-factory-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1")));
        VaubanContainerBuilder builder = new VaubanContainerBuilder();
        ext.beforeStart(new VaubanCustomizer(builder));

        Object factory = registeredFactory(builder, MansartPoolHolder.class);
        assertNotNull(factory, "a factory is registered for MansartPoolHolder");
        assertTrue(((io.vidocq.jakartaee.vauban.core.BeanFactory<?>) factory).create() instanceof MansartPoolHolder);
    }

    /** The factory the builder holds for {@code type}, read from its private map: the builder exposes none. */
    static Object registeredFactory(VaubanContainerBuilder builder, Class<?> type) throws ReflectiveOperationException {
        var field = VaubanContainerBuilder.class.getDeclaredField("factories");
        field.setAccessible(true);
        for (var entry : ((Map<?, ?>) field.get(builder)).entrySet()) {
            if (entry.getKey().toString().equals(type.getName())) {
                return entry.getValue();
            }
        }
        return null;
    }

    @Test
    void allTypedPropertiesAreParsed() {
        ext.configure(MapConfig.of(Map.ofEntries(
                Map.entry("vidocq.pool.url",                    "jdbc:h2:mem:vid-pool-typed-" + UUID.randomUUID()),
                Map.entry("vidocq.pool.username",               "sa"),
                Map.entry("vidocq.pool.password",               "secret"),
                Map.entry("vidocq.pool.minIdle",                "2"),
                Map.entry("vidocq.pool.maxSize",                "20"),
                Map.entry("vidocq.pool.acquireTimeout",         "PT3S"),
                Map.entry("vidocq.pool.idleTimeout",            "PT2M"),
                Map.entry("vidocq.pool.maxLifetime",            "PT15M"),
                Map.entry("vidocq.pool.validationTimeout",      "PT500S"),
                Map.entry("vidocq.pool.validation",             "on_borrow"),
                Map.entry("vidocq.pool.validationQuery",        "SELECT 1"),
                Map.entry("vidocq.pool.leakDetectionThreshold", "PT30S")
        )));
        PoolConfig cfg = ext.poolConfig();
        assertEquals(2, cfg.minIdle());
        assertEquals(20, cfg.maxSize());
        assertEquals(Duration.ofSeconds(3), cfg.acquireTimeout());
        assertEquals(Duration.ofMinutes(2), cfg.idleTimeout());
        assertEquals(Duration.ofMinutes(15), cfg.maxLifetime());
        assertEquals(Duration.ofSeconds(500), cfg.validationTimeout());
        assertEquals(ValidationMode.ON_BORROW, cfg.validation());
        assertEquals("SELECT 1", cfg.validationQuery());
        assertEquals(Duration.ofSeconds(30), cfg.leakDetectionThreshold());
        assertEquals("secret", cfg.password());
    }

    @Test
    void xaTrueAutoDetectsTheDriverXaDataSource() {
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:vid-pool-xa;DB_CLOSE_DELAY=-1",
                "vidocq.pool.username", "sa",
                "vidocq.pool.xa", "true"
        )));
        assertEquals("org.h2.jdbcx.JdbcDataSource", ext.poolConfig().xaDataSourceClassName(),
                "xa=true must auto-detect the H2 XADataSource from the URL");
    }

    @Test
    void explicitXaDataSourceClassWinsAndImpliesXa() {
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:vid-pool-xa2;DB_CLOSE_DELAY=-1",
                "vidocq.pool.username", "sa",
                "vidocq.pool.xaDataSourceClass", "com.example.CustomXADataSource"
        )));
        assertEquals("com.example.CustomXADataSource", ext.poolConfig().xaDataSourceClassName());
    }

    @Test
    void xaTrueOnUnknownDriverFailsLoudly() {
        var config = MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:exotic:whatever",
                "vidocq.pool.xa", "true"
        ));
        assertThrows(IllegalArgumentException.class, () -> ext.configure(config),
                "xa=true without a derivable XADataSource class must fail at configure time");
    }

    @Test
    void xaOnUnknownDriverNamesTheUrlWithoutItsCredentials() {
        var config = MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:exotic://app:s3cret@db.example/app;password=s3cret;mode=x",
                "vidocq.pool.xa", "true"
        ));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> ext.configure(config));
        assertTrue(failure.getMessage().contains("'jdbc:exotic://db.example/app;mode=x'"), failure.getMessage());
        assertFalse(failure.getMessage().contains("s3cret"), failure.getMessage());
    }

    @Test
    void xaOnMysqlNeverNamesAPasswordThatHoldsASemicolon() {
        // MySQL takes a ; in user info, past the part the redactor looks for it in: the URL fails closed
        var config = MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:mysql://app:pa;ss@db.example/app",
                "vidocq.pool.xa", "true"
        ));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> ext.configure(config));
        assertTrue(failure.getMessage().contains("'jdbc:mysql:…'"), failure.getMessage());
        assertFalse(failure.getMessage().contains("app:pa"), failure.getMessage());
        assertFalse(failure.getMessage().contains("ss@"), failure.getMessage());
    }

    /** BUG-20261204-54: the pool opened with its default maxSize, and nothing said why. */
    @Test
    void aMistypedKeyIsLoggedAndThePoolStillOpens() {
        var warnings = new ArrayList<String>();
        var handler = new Handler() {
            @Override public void publish(LogRecord line) {
                if (Level.WARNING.equals(line.getLevel())) warnings.add(line.getMessage());
            }
            @Override public void flush() { /* nothing is buffered */ }
            @Override public void close() { /* nothing is open */ }
        };
        Logger logger = Logger.getLogger(MansartPoolExtension.class.getName());
        logger.addHandler(handler);
        try {
            ext.configure(MapConfig.of(Map.of("vidocq.pool.url", "jdbc:h2:mem:mistyped",
                    "vidocq.pool.maxsize", "3")));
        } finally {
            logger.removeHandler(handler);
        }

        assertEquals(10, ext.poolConfig().maxSize());
        assertEquals(List.of("vidocq.pool.maxsize is ignored: no such setting of a pool. Did you mean "
                + "vidocq.pool.maxSize?"), warnings);
    }

    /**
     * Vidocq/vidocq#1292: with named pools and no {@code vidocq.pool.url}, a plain {@code @Inject DataSource} has no
     * bean, and the container says only "Unsatisfied dependency". The log, just before, says what to write.
     */
    @Test
    void namedPoolsWithoutADefaultOneSayWhatToWriteForAPlainInjection() {
        var infos = new ArrayList<String>();
        var handler = new Handler() {
            @Override public void publish(LogRecord line) {
                if (Level.INFO.equals(line.getLevel())) infos.add(line.getMessage());
            }
            @Override public void flush() { /* nothing is buffered */ }
            @Override public void close() { /* nothing is open */ }
        };
        Logger logger = Logger.getLogger(MansartPoolExtension.class.getName());
        logger.addHandler(handler);
        try {
            ext.configure(MapConfig.of(Map.of(
                    "vidocq.pool.orders.url", "jdbc:h2:mem:vid-nodefault-orders-" + UUID.randomUUID(),
                    "vidocq.pool.audit.url", "jdbc:h2:mem:vid-nodefault-audit-" + UUID.randomUUID())));
        } finally {
            logger.removeHandler(handler);
        }

        assertEquals(1, infos.stream().filter(m -> m.contains("no @Default pool")).count(), infos.toString());
        String note = infos.stream().filter(m -> m.contains("no @Default pool")).findFirst().orElseThrow();
        assertTrue(note.contains("[audit, orders]"), note);
        assertTrue(note.contains("@Inject @Named(\"audit\") DataSource"), note);
        assertTrue(note.contains("vidocq.pool.url"), note);
    }

    @Test
    void aDefaultPoolWithNamedOnesHasNoSuchNote() {
        var infos = new ArrayList<String>();
        var handler = new Handler() {
            @Override public void publish(LogRecord line) {
                infos.add(line.getMessage());
            }
            @Override public void flush() { /* nothing is buffered */ }
            @Override public void close() { /* nothing is open */ }
        };
        Logger logger = Logger.getLogger(MansartPoolExtension.class.getName());
        logger.addHandler(handler);
        try {
            ext.configure(MapConfig.of(Map.of(
                    "vidocq.pool.url", "jdbc:h2:mem:vid-withdefault-" + UUID.randomUUID(),
                    "vidocq.pool.audit.url", "jdbc:h2:mem:vid-withdefault-audit-" + UUID.randomUUID())));
        } finally {
            logger.removeHandler(handler);
        }

        assertTrue(infos.stream().noneMatch(m -> m.contains("no @Default pool")), infos.toString());
    }

    @Test
    void invalidConfigSurfaced() {
        // maxSize < 1 → Builder.build() throws IllegalArgumentException
        var config = MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:bad",
                "vidocq.pool.maxSize", "0"
        ));
        assertThrows(IllegalArgumentException.class, () -> ext.configure(config));
    }

    @Test
    void onStopIsIdempotent() {
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:vid-pool-stop-" + UUID.randomUUID()
        )));
        ext.beforeStart(new VaubanCustomizer());
        assertNotNull(ext.pool());
        ext.onStop();
        assertNull(ext.pool(), "pool reference cleared after stop");
        assertDoesNotThrow(() -> ext.onStop(), "second onStop must be a no-op");
    }

    @Test
    void namedDatasourcesAreDiscoveredRegisteredAndIsolated() throws Exception {
        String analyticsUrl = "jdbc:h2:mem:vid-named-analytics-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String auditUrl     = "jdbc:h2:mem:vid-named-audit-"     + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.url",               "jdbc:h2:mem:vid-named-default-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "vidocq.pool.analytics.url",     analyticsUrl,
                "vidocq.pool.analytics.username", "sa",
                "vidocq.pool.analytics.maxSize", "5",
                "vidocq.pool.audit.url",         auditUrl
        )));
        // Both names discovered from vidocq.pool.<name>.url; the @Default vidocq.pool.url is excluded.
        assertEquals(Set.of("analytics", "audit"), ext.namedConfigs().keySet());
        assertEquals(5, ext.namedConfigs().get("analytics").maxSize(), "per-name suffix honoured");
        assertNotNull(ext.poolConfig(), "@Default pool still configured alongside named pools");

        ext.beforeStart(new VaubanCustomizer());

        DataSource analytics = NamedDataSourceRegistry.require("analytics");
        DataSource audit     = NamedDataSourceRegistry.require("audit");
        assertNotSame(analytics, audit, "each name must back a distinct pool");

        // Prove isolation: a table created in 'analytics' must be invisible from 'audit'.
        try (Connection c = analytics.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TABLE t(id INT)");
            st.execute("INSERT INTO t VALUES (1)");
        }
        try (Connection c = analytics.getConnection(); var st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
        try (Connection c = audit.getConnection(); var st = c.createStatement()) {
            assertThrows(SQLException.class, () -> st.executeQuery("SELECT COUNT(*) FROM t"),
                    "audit must be a distinct database — table 't' must not exist there");
        }

        ext.onStop();
        assertThrows(IllegalStateException.class, () -> NamedDataSourceRegistry.require("analytics"),
                "named pools unregistered on stop");
        assertThrows(IllegalStateException.class, () -> NamedDataSourceRegistry.require("audit"));
    }

    /** Test-only fake for the legacy {@code VidocqConfig} backed by a plain map. */
    private record MapConfig(Map<String, String> data) implements VidocqConfig {
        @Override public <T> Optional<T> getValue(String key, Class<T> type) {
            return getValue(key).map(type::cast);
        }
        @Override public <T> java.util.List<T> getValues(String key, Class<T> elementType) {
            return java.util.List.of();
        }
        @Override public Iterable<io.vidocq.runtime.spi.config.ConfigSource> getConfigSources() {
            return java.util.List.of();
        }
        static MapConfig of(Map<String, String> data) { return new MapConfig(data); }
        @Override public Optional<String> getValue(String key) {
            return Optional.ofNullable(data.get(key));
        }
        @Override public Iterable<String> getPropertyNames() {
            return data.keySet();
        }
    }
}
