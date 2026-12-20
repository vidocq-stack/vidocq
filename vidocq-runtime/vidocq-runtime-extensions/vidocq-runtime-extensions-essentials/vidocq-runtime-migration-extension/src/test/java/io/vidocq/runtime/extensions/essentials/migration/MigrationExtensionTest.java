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
package io.vidocq.runtime.extensions.essentials.migration;

import io.vidocq.runtime.core.config.ConfigKeyAudit;
import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.extensions.essentials.migration.live.MigrationControl;
import io.vidocq.runtime.extensions.essentials.migration.live.MigrationLive;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqConfiguration;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.report.StartupReportContext;
import io.vidocq.runtime.spi.report.StartupReportSection;
import io.vidocq.runtime.spi.report.Verbosity;
import io.vidocq.vauban.core.container.VaubanContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vidocq/vidocq#143: the {@code migrate}/{@code clean-and-migrate} actions and the {@code migration} panel itself
 * moved to the {@code -dev} companion module; what stays here is the configuration, the report, and the
 * {@link MigrationControl} the extension publishes through {@link MigrationLive} for that panel to read.
 */
class MigrationExtensionTest {

    /** {@link MigrationExtension#configure} publishes to the static holder: never leak one test into the next. */
    @AfterEach
    void clearTheLiveHolder() {
        MigrationLive.clear();
    }

    @Test
    void defaultTargetIsBuiltFromPoolUrl() {
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:x", "vidocq.pool.username", "sa")));
        assertEquals(1, targets.size());
        assertEquals("default", targets.get(0).dataSourceName());
        assertEquals("jdbc:h2:mem:x", targets.get(0).jdbcUrl());
        assertEquals("sa", targets.get(0).username());
        assertTrue(targets.get(0).locations().isEmpty(), "empty → backend default");
    }

    @Test
    void namedDatasourceIsOptInViaLocations() {
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def",
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.audit.locations", "classpath:db/audit")));
        assertEquals(2, targets.size());
        var audit = targets.stream().filter(t -> "audit".equals(t.dataSourceName())).findFirst().orElseThrow();
        assertEquals("jdbc:h2:mem:audit", audit.jdbcUrl());
        assertEquals(List.of("classpath:db/audit"), audit.locations());
    }

    @Test
    void noPoolUrlMeansNoTargets() {
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of()));
        assertTrue(targets.isEmpty());
    }

    @Test
    void selectReturnsUniqueBackend() {
        var fake = new FakeMigrator("vdsmlt");
        var result = MigrationExtension.select(List.of(fake), Optional.empty());
        assertSame(fake, result);
    }

    @Test
    void selectThrowsOnEmpty() {
        List<SchemaMigrator> none = List.of();
        Optional<String> anyEngine = Optional.empty();
        assertThrows(IllegalStateException.class, () -> MigrationExtension.select(none, anyEngine));
    }

    @Test
    void selectThrowsAmbiguousWhenNoEngine() {
        var first = new FakeMigrator("vdsmlt");
        var other = new FakeMigrator("other");
        List<SchemaMigrator> both = List.of(first, other);
        Optional<String> anyEngine = Optional.empty();
        assertThrows(IllegalStateException.class, () -> MigrationExtension.select(both, anyEngine));
    }

    @Test
    void selectDisambiguatesByEngineWhenSeveral() {
        var first = new FakeMigrator("vdsmlt");
        var other = new FakeMigrator("other");
        assertSame(other, MigrationExtension.select(List.of(first, other), Optional.of("other")));
    }

    @Test
    void namedDatasourceWithoutLocationsIsSkipped() {
        // a named datasource present in the pool but with NO vidocq.migration.<name>.locations is opt-out.
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def",
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit")));
        assertEquals(List.of("default"),
                targets.stream().map(MigrationTarget::dataSourceName).toList());
    }

    @Test
    void disabledShortCircuitsBeforeBackendSelection() {
        // enabled=false must skip everything — even though a pool.url is set and NO backend is on the
        // path, which would otherwise make configure() throw at select().
        MigrationExtension ext = new MigrationExtension();
        ext.configure(MapConfig.of(Map.of(
                "vidocq.migration.enabled", "false",
                "vidocq.pool.url", "jdbc:h2:mem:x")));
        assertDoesNotThrow(() -> ext.beforeStart(null));
    }

    @Test
    void twoBackendsTogetherNeedTheEngineKey() {
        List<SchemaMigrator> both = List.of(new FakeMigrator("other"), new FakeMigrator("vdsmlt"));

        Optional<String> noEngine = Optional.empty();

        var e = assertThrows(IllegalStateException.class, () -> MigrationExtension.select(both, noEngine));

        assertTrue(e.getMessage().contains("multiple backends present [other, vdsmlt]"), e.getMessage());
        assertTrue(e.getMessage().contains("set vidocq.migration.engine to one of them"), e.getMessage());
        assertEquals("vdsmlt", MigrationExtension.select(both, Optional.of("vdsmlt")).engine());
        assertEquals("other", MigrationExtension.select(both, Optional.of("OTHER")).engine());
    }

    // ── vidocq#96 ─────────────────────────────────────────────────────────────

    @Test
    void theDefaultLocationsKeyOverridesTheDefaultDatasourceAlone() {
        // vidocq.migration.locations starts with "vidocq.migration." and ends with ".locations", which share
        // its dot: the named-datasource scan used to call substring(17, 16) on it and fail the boot.
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:x",
                "vidocq.migration.locations", "filesystem:src/main/resources/db/migration")));
        assertEquals(List.of("default"), targets.stream().map(MigrationTarget::dataSourceName).toList());
        assertEquals(List.of("filesystem:src/main/resources/db/migration"), targets.get(0).locations());
    }

    @Test
    void theDefaultLocationsKeyNextToANamedOne() {
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def",
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.locations", "classpath:db/main",
                "vidocq.migration.audit.locations", "classpath:db/audit")));
        assertEquals(List.of("default", "audit"), targets.stream().map(MigrationTarget::dataSourceName).toList());
        assertEquals(List.of("classpath:db/main"), targets.get(0).locations());
        assertEquals(List.of("classpath:db/audit"), targets.get(1).locations());
    }

    @Test
    void strictModeIsOptInAndReachesEveryTarget() {
        Map<String, String> pools = Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def",
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.audit.locations", "classpath:db/audit");
        assertTrue(MigrationExtension.buildTargets(MapConfig.of(pools)).stream()
                .noneMatch(MigrationTarget::failOnMissingLocations), "off by default");
        var strict = new java.util.HashMap<>(pools);
        strict.put("vidocq.migration.failOnMissingLocations", "true");
        assertTrue(MigrationExtension.buildTargets(MapConfig.of(strict)).stream()
                .allMatch(MigrationTarget::failOnMissingLocations));
    }

    @Test
    void theDeclaredKeysAreExactSoATypoIsReadByNothing() {
        MigrationExtension ext = new MigrationExtension(() -> List.of(new FakeMigrator("vdsmlt")));
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def",
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.audit.locations", "classpath:db/audit",
                "vidocq.migration.location", "classpath:db/typo")));
        assertEquals(Set.of("vidocq.migration.enabled", "vidocq.migration.engine", "vidocq.migration.locations",
                "vidocq.migration.failOnMissingLocations", "vidocq.migration.cleanDisabled", "vidocq.migration.table",
                "vidocq.migration.audit.locations", "vidocq.migration.audit.cleanDisabled",
                "vidocq.migration.audit.table"), ext.configKeys());
        assertEquals(List.of("vidocq.migration.location"), ConfigKeyAudit.unconsumedKeys(List.of(
                "vidocq.pool.url", "vidocq.migration.audit.locations", "vidocq.migration.location"),
                ext.configKeys()), "a prefix vidocq.migration.* would consume the typo too, and hide it");
    }

    // ── vidocq#96 task 4: startup report ────────────────────────────────────────

    @Test
    void aDatasourceThatFoundNothingIsReportedAtEveryLevel() {
        MigrationExtension ext = new MigrationExtension(() -> List.of(
                new FakeMigrator("vdsmlt", new MigrationResult(0, "(none)", true), List.of("classpath:db/migration"))));
        ext.configure(MapConfig.of(Map.of("vidocq.pool.url", "jdbc:h2:mem:x")));
        ext.beforeStart(null);
        RecordedSection section = new RecordedSection();

        ext.contribute(new ReportContext(Verbosity.OFF), section);

        assertEquals("vdsmlt: default not migrated", section.summary);
        assertEquals(List.of(new RecordedSection.Anomaly("VIDOCQ-MIG-001",
                "datasource default: no migration found in [classpath:db/migration] and none in its schema history;"
                        + " the schema was not migrated",
                "Check vidocq.migration.locations and that the scripts are in the application")), section.anomalies);
    }

    @Test
    void aNamedDatasourceThatFoundNothingNamesItsOwnKey() {
        MigrationExtension ext = new MigrationExtension(() -> List.of(
                new FakeMigrator("vdsmlt", new MigrationResult(0, "(none)", true), List.of("classpath:db/migration"))));
        ext.configure(MapConfig.of(Map.of(
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.audit.locations", "classpath:db/audit")));
        ext.beforeStart(null);
        RecordedSection section = new RecordedSection();

        ext.contribute(new ReportContext(Verbosity.SUMMARY), section);

        assertEquals(1, section.anomalies.size());
        assertEquals("datasource audit: no migration found in [classpath:db/audit] and none in its schema history;"
                + " the schema was not migrated", section.anomalies.get(0).message());
        assertEquals("Check vidocq.migration.audit.locations and that the scripts are in the application",
                section.anomalies.get(0).hint());
    }

    @Test
    void aMigratedDatasourceIsSummarisedThenDetailed() {
        MigrationExtension ext = new MigrationExtension(() -> List.of(
                new FakeMigrator("vdsmlt", new MigrationResult(2, "2", false), List.of("classpath:db/migration"))));
        ext.configure(MapConfig.of(Map.of("vidocq.pool.url", "jdbc:h2:mem:x")));
        ext.beforeStart(null);
        RecordedSection section = new RecordedSection();

        ext.contribute(new ReportContext(Verbosity.DETAILED), section);

        assertEquals("vdsmlt: default 2 applied, version 2", section.summary);
        assertEquals(List.of("default=[2 applied, version 2]", "default locations=[classpath:db/migration]"),
                section.rows);
        assertTrue(section.anomalies.isEmpty());
    }

    @Test
    void anIdleOrDisabledMigrationSaysSo() {
        MigrationExtension idle = new MigrationExtension(List::of);
        idle.configure(MapConfig.of(Map.of()));
        RecordedSection idleSection = new RecordedSection();
        idle.contribute(new ReportContext(Verbosity.DETAILED), idleSection);
        assertEquals("idle: no vidocq.pool[.<name>].url", idleSection.summary);

        MigrationExtension disabled = new MigrationExtension(List::of);
        disabled.configure(MapConfig.of(Map.of("vidocq.migration.enabled", "false", "vidocq.pool.url", "jdbc:h2:mem:x")));
        RecordedSection disabledSection = new RecordedSection();
        disabled.contribute(new ReportContext(Verbosity.DETAILED), disabledSection);
        assertEquals("disabled: vidocq.migration.enabled=false", disabledSection.summary);
    }

    @Test
    void aTwoValueResultNeverSaysNothingWasFound() {
        assertFalse(new MigrationResult(0, "(none)").nothingFound());
    }

    // ── vidocq#120: migrate and clean-and-migrate ───────────────────────────────

    @Test
    void cleanIsDisabledUnlessItsKeyIsFalse() {
        Map<String, String> pools = new HashMap<>(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def",
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.audit.locations", "classpath:db/audit"));
        assertTrue(MigrationExtension.buildTargets(MapConfig.of(pools)).stream()
                .allMatch(MigrationTarget::cleanDisabled), "disabled by default, as every backend's own");
        pools.put("vidocq.migration.cleanDisabled", "yes");
        pools.put("vidocq.migration.audit.cleanDisabled", " False ");
        var targets = MigrationExtension.buildTargets(MapConfig.of(pools));
        assertTrue(targets.get(0).cleanDisabled(), "anything but false keeps it disabled");
        assertFalse(targets.get(1).cleanDisabled());
    }

    // ── VDSMLT: the history table of a datasource ───────────────────────────────

    @Test
    void tableKeyReachesTheTarget() {
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def",
                "vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.audit.locations", "classpath:db/audit",
                "vidocq.migration.table", "app.history",
                "vidocq.migration.audit.table", "audit_history")));
        assertEquals("app.history", targets.get(0).historyTable());
        assertEquals("audit_history", targets.get(1).historyTable());
    }

    @Test
    void noTableKeyLeavesTheBackendsDefault() {
        var targets = MigrationExtension.buildTargets(MapConfig.of(Map.of("vidocq.pool.url", "jdbc:h2:mem:def")));
        assertNull(targets.get(0).historyTable());
    }

    @Test
    void anInvalidTableNameStopsTheStart() {
        MigrationExtension ext = new MigrationExtension(() -> List.of(new FakeMigrator("vdsmlt")));
        var config = MapConfig.of(Map.of("vidocq.pool.url", "jdbc:h2:mem:def", "vidocq.migration.table", "drop table x;--"));

        var e = assertThrows(IllegalStateException.class, () -> ext.configure(config));

        assertTrue(e.getMessage().contains("vidocq.migration.table"), e.getMessage());
    }

    @Test
    void anInvalidTableNameOfANamedDatasourceNamesItsKey() {
        MigrationExtension ext = new MigrationExtension(() -> List.of(new FakeMigrator("vdsmlt")));
        var config = MapConfig.of(Map.of("vidocq.pool.audit.url", "jdbc:h2:mem:audit",
                "vidocq.migration.audit.locations", "classpath:db/audit",
                "vidocq.migration.audit.table", "a.b.c"));

        var e = assertThrows(IllegalStateException.class, () -> ext.configure(config));

        assertTrue(e.getMessage().contains("vidocq.migration.audit.table"), e.getMessage());
    }

    @Test
    void tableNamesAreAnIdentifierOptionallyPrefixedByASchema() {
        for (String valid : List.of("history", "_h1", "app.history", "A_b.C_d")) {
            var config = MapConfig.of(Map.of(
                    "vidocq.pool.url", "jdbc:h2:mem:def", "vidocq.migration.table", valid));
            assertDoesNotThrow(() -> MigrationExtension.buildTargets(config), valid);
        }
        for (String invalid : List.of("1history", "a-b", "a b", ".h", "a.", "a.b.c", "a;b", "a\"b")) {
            var config = MapConfig.of(Map.of(
                    "vidocq.pool.url", "jdbc:h2:mem:def", "vidocq.migration.table", invalid));
            assertThrows(IllegalStateException.class, () -> MigrationExtension.buildTargets(config), invalid);
        }
    }

    // ── vidocq#143: the panel and its actions moved to -dev; the control and the report stay here ───────────────

    @Test
    void thePasswordNeverReachesTheControlOrTheReport() {
        SchemaFake schema = new SchemaFake("1");
        MigrationExtension ext = booted(schema, Map.of(
                "vidocq.pool.url", "jdbc:h2:mem:def", "vidocq.pool.username", "sa",
                "vidocq.pool.password", "s3cr3t", "vidocq.migration.cleanDisabled", "false"));
        schema.available.add("2");
        List<String> results = List.of(ext.migrateNow("default"), ext.cleanAndMigrate("default"));
        RecordedSection section = new RecordedSection();
        ext.contribute(new ReportContext(Verbosity.DETAILED), section);

        assertEquals("s3cr3t", schema.lastPassword, "the backend gets it");
        assertEquals(1, schema.cleans, "clean-and-migrate cleaned the schema once");
        for (String text : List.of(results.toString(), ext.outcomes().toString(),
                MigrationLive.control().outcomes().toString(), section.summary,
                section.rows.toString(), schema.lastTarget.toString())) {
            assertFalse(text.contains("s3cr3t"), text);
        }
    }

    @Test
    void neitherLiveOutcomeNorMigrationInfoDeclareACredentialField() {
        Set<String> suspicious = Set.of("password", "credential", "secret", "token");
        for (Class<?> type : List.of(MigrationControl.LiveOutcome.class, MigrationInfo.class)) {
            for (RecordComponent component : type.getRecordComponents()) {
                String name = component.getName().toLowerCase(Locale.ROOT);
                assertFalse(suspicious.stream().anyMatch(name::contains),
                        type.getSimpleName() + "." + component.getName());
            }
        }
    }

    /**
     * The extension is a public class in an exported package: its operations stay package-private, and what the
     * {@code -dev} panel reaches is a private adapter published through {@link MigrationLive}.
     */
    @Test
    void theControlIsAnAdapterAndTheOperationsStayPackagePrivate() {
        MigrationExtension ext = booted(new SchemaFake("1"), Map.of("vidocq.pool.url", "jdbc:h2:mem:def"));
        MigrationControl control = MigrationLive.control();

        assertNotNull(control);
        assertNotSame(ext, control);
        assertFalse(MigrationControl.class.isAssignableFrom(MigrationExtension.class));
        for (Method m : MigrationExtension.class.getDeclaredMethods()) {
            if (Set.of("migrateNow", "cleanAndMigrate", "outcomes", "dataSources").contains(m.getName())) {
                assertFalse(Modifier.isPublic(m.getModifiers()), m.toString());
            }
        }
        assertEquals(List.of("default"), control.dataSources());
        assertEquals("1", control.outcomes().get(0).version());
    }

    @Test
    void aStoppedExtensionRunsNothing() {
        SchemaFake schema = new SchemaFake("1");
        MigrationExtension ext = booted(schema, Map.of("vidocq.pool.url", "jdbc:h2:mem:def"));
        ext.onStop();

        assertThrows(IllegalStateException.class, () -> ext.migrateNow("default"));
        assertEquals(1, schema.migrations, "the boot's only");
    }

    @Test
    void anUnknownDatasourceIsRefused() {
        MigrationExtension ext = booted(new SchemaFake("1"), Map.of("vidocq.pool.url", "jdbc:h2:mem:def"));
        assertThrows(IllegalArgumentException.class, () -> ext.migrateNow("audit"));
    }

    /** The extension through a boot: configured (which publishes it, see {@link #clearTheLiveHolder}), migrated,
     * started in a dev launch. */
    private static MigrationExtension booted(SchemaMigrator backend, Map<String, String> config) {
        MigrationExtension ext = new MigrationExtension(() -> List.of(backend));
        ext.configure(MapConfig.of(config));
        ext.beforeStart(null);
        ext.onStart(new StartContext(LaunchMode.DEV));
        return ext;
    }

    // ── test doubles ─────────────────────────────────────────────────────────

    /** The one source of a real configuration: the extension reads it with the rules of an application. */
    private record MapConfig(Map<String, String> data) implements io.vidocq.runtime.spi.config.ConfigSource {
        static VidocqConfig of(Map<String, String> data) {
            return new VidocqConfigImpl(List.of(new MapConfig(data)));
        }
        @Override public String getName() { return "test"; }
        @Override public int getOrdinal() { return 100; }
        @Override public String getValue(String key) { return data.get(key); }
        @Override public Set<String> getPropertyNames() { return data.keySet(); }
    }

    private record FakeMigrator(String engine, MigrationResult result, List<String> defaultLocations)
            implements SchemaMigrator {
        FakeMigrator(String engine) {
            this(engine, new MigrationResult(0, "fake"), List.of());
        }

        @Override public MigrationResult migrate(MigrationTarget target) {
            return result;
        }
    }

    /**
     * A schema in memory: the versions its locations hold, those applied, oldest first, and how often it was
     * migrated and cleaned; each migration is described {@code V<version>} and installed at a fixed instant.
     */
    private static final class SchemaFake implements SchemaMigrator {
        final List<String> available = new ArrayList<>();
        final List<String> applied = new ArrayList<>();
        int migrations;
        int cleans;
        RuntimeException failure;
        boolean applyNothing;
        String lastPassword;
        MigrationTarget lastTarget;

        SchemaFake(String... versions) {
            available.addAll(List.of(versions));
        }

        @Override public String engine() { return "vdsmlt"; }

        @Override public MigrationResult migrate(MigrationTarget target) {
            lastPassword = target.password();
            lastTarget = target;
            if (failure != null) {
                throw failure;
            }
            migrations++;
            List<String> pending = applyNothing ? List.of() : pending();
            applied.addAll(pending);
            return new MigrationResult(pending.size(), applied.isEmpty() ? "(none)" : applied.getLast(), false);
        }

        @Override public MigrationInfo info(MigrationTarget target) {
            return new MigrationInfo(
                    applied.stream().map(v -> new MigrationInfo.Migration(v, "V" + v, "SQL",
                            "2026-09-23T10:00:00Z", "Success")).toList(),
                    pending().stream().map(v -> new MigrationInfo.Migration(v, "V" + v, "SQL", null, "Pending"))
                            .toList());
        }

        @Override public void clean(MigrationTarget target) {
            cleans++;
            applied.clear();
        }

        private List<String> pending() {
            return available.stream().filter(v -> !applied.contains(v)).toList();
        }
    }

    private record StartContext(LaunchMode launchMode) implements ExtensionContext {
        @Override public VaubanContainer container() { return null; }
        @Override public VidocqConfiguration configuration() { return null; }
        @Override public VidocqConfig config() { return null; }
    }

    /** What a contributor writes: its summary, its rows and lists as {@code key=[values]}, its anomalies. */
    private static final class RecordedSection implements StartupReportSection {
        record Anomaly(String code, String message, String hint) {}

        String summary;
        final List<String> rows = new ArrayList<>();
        final List<Anomaly> anomalies = new ArrayList<>();

        @Override public StartupReportSection summary(String text) { summary = text; return this; }
        @Override public StartupReportSection row(String key, Object value) {
            rows.add(key + "=[" + value + "]");
            return this;
        }
        @Override public StartupReportSection list(String key, Collection<String> items) {
            rows.add(key + "=" + items);
            return this;
        }
        @Override public StartupReportSection secret(String key, boolean configured) {
            throw new UnsupportedOperationException();
        }
        @Override public StartupReportSection listener(String name, String boundBaseUri) {
            throw new UnsupportedOperationException();
        }
        @Override public StartupReportSection route(String listener, String method, String path, String handler) {
            throw new UnsupportedOperationException();
        }
        @Override public StartupReportSection anomaly(String code, String message, String hint) {
            anomalies.add(new Anomaly(code, message, hint));
            return this;
        }
    }

    private record ReportContext(Verbosity verbosity) implements StartupReportContext {
        @Override public LaunchMode launchMode() { return LaunchMode.DEV; }
        @Override public boolean hasBeanOfType(String typeName) { return false; }
        @Override public <T> Optional<T> lookup(Class<T> type) { return Optional.empty(); }
        @Override public List<String> routeUrls(String handlerClassName) { return List.of(); }
    }

    @Test
    void migratorsAreLookedUpThroughTheContextLoader() {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        ClassLoader application = new ClassLoader(previous) { };
        Thread.currentThread().setContextClassLoader(application);
        try {
            assertSame(application, MigrationExtension.backendLoader(),
                    "a migrator shipped in the application layer is only visible through it");
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void withoutAContextLoaderTheExtensionsOwnIsUsed() {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(null);
        try {
            assertSame(MigrationExtension.class.getClassLoader(), MigrationExtension.backendLoader());
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
}
