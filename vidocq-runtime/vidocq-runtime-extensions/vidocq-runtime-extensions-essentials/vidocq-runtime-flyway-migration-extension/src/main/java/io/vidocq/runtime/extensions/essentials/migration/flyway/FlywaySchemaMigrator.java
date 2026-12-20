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
package io.vidocq.runtime.extensions.essentials.migration.flyway;

import io.vidocq.runtime.extensions.essentials.migration.MigrationInfo;
import io.vidocq.runtime.extensions.essentials.migration.MigrationResult;
import io.vidocq.runtime.extensions.essentials.migration.MigrationTarget;
import io.vidocq.runtime.extensions.essentials.migration.SchemaMigrator;
import io.vidocq.runtime.spi.ApplicationLayer;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreLocationPrefix;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.Location;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.output.MigrateResult;

import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.function.Function;

/**
 * Flyway-backed {@link SchemaMigrator}.
 *
 * <p>Flyway loads scripts, drivers and Java migrations through the application's class loader, the thread
 * context class loader. When Vidocq booted the application in a module layer of its own, that loader may list no
 * directory, so the {@code classpath:} locations are listed from the layer's modules instead
 * ({@link ApplicationLayerMigrations}, vidocq#96).
 */
public final class FlywaySchemaMigrator implements SchemaMigrator {

    private static final System.Logger LOG = System.getLogger(FlywaySchemaMigrator.class.getName());
    private static final String DEFAULT_LOCATION = "classpath:db/migration";

    @Override
    public String engine() {
        return "flyway";
    }

    @Override
    public List<String> defaultLocations() {
        return List.of(DEFAULT_LOCATION);
    }

    @Override
    public MigrationResult migrate(MigrationTarget t) {
        return migrate(t, currentLister(), applicationLoader());
    }

    /**
     * {@link #migrate(MigrationTarget)} with the application's files and loader given, for the tests.
     *
     * @param lister the files under a directory of the application layer, or {@code null} without a layer,
     *               where Flyway's own scanner lists the locations
     * @param loader the loader Flyway reads scripts and loads classes with
     */
    MigrationResult migrate(MigrationTarget t, Function<String, List<String>> lister, ClassLoader loader) {
        Flyway flyway = load(t, lister, loader);
        MigrateResult r = flyway.migrate();
        // Nothing ran and there was no version before: either nothing was found, or the history holds
        // repeatable migrations only, which have no version. Only the second look tells them apart.
        boolean nothingFound = r.migrationsExecuted == 0 && r.initialSchemaVersion == null
                && flyway.info().all().length == 0;
        if (nothingFound && t.failOnMissingLocations()) {
            // Flyway's own scanner resolves a folder whose only file is a README (BUG-20261205-23).
            throw new FlywayException("Datasource " + t.dataSourceName() + ": none of the locations "
                    + Arrays.toString(flyway.getConfiguration().getLocations()) + " holds a migration");
        }
        return new MigrationResult(r.migrationsExecuted, version(r), nothingFound);
    }

    /** Flyway's {@code info}: the migrations its schema history records, and those still to run. */
    @Override
    public MigrationInfo info(MigrationTarget t) {
        return info(t, currentLister(), applicationLoader());
    }

    /** {@link #info(MigrationTarget)} with the application's files and loader given, for the tests. */
    MigrationInfo info(MigrationTarget t, Function<String, List<String>> lister, ClassLoader loader) {
        org.flywaydb.core.api.MigrationInfoService info = load(t, lister, loader).info();
        return new MigrationInfo(migrations(info.applied()), migrations(info.pending()));
    }

    /**
     * Flyway's {@code clean}, which drops every object of the schemas it manages. Flyway refuses it unless its
     * {@code cleanDisabled} is {@code false}, which it is here only when the target's is: refused otherwise, with
     * nothing dropped.
     *
     * @throws IllegalStateException when the target's {@code cleanDisabled} is {@code true}
     */
    @Override
    public void clean(MigrationTarget t) {
        clean(t, currentLister(), applicationLoader());
    }

    /** {@link #clean(MigrationTarget)} with the application's files and loader given, for the tests. */
    void clean(MigrationTarget t, Function<String, List<String>> lister, ClassLoader loader) {
        if (t.cleanDisabled()) {
            throw new IllegalStateException("clean is disabled for datasource " + t.dataSourceName());
        }
        load(t, lister, loader).clean();
    }

    /** A Flyway for {@code t}, its {@code cleanDisabled} that of the target. */
    private static Flyway load(MigrationTarget t, Function<String, List<String>> lister, ClassLoader loader) {
        String[] locations = t.locations().isEmpty()
                ? new String[]{DEFAULT_LOCATION}
                : t.locations().toArray(String[]::new);
        FluentConfiguration configuration = Flyway.configure(loader)
                .dataSource(t.jdbcUrl(), t.username(), t.password())
                .locations(locations)
                .failOnMissingLocations(t.failOnMissingLocations())
                .cleanDisabled(t.cleanDisabled());
        if (t.historyTable() != null) {
            if (t.historyTable().indexOf('.') >= 0) {
                // Flyway quotes the value as one identifier: "app.history" would be a table of that name
                throw new IllegalStateException(tableKey(t) + "=" + t.historyTable() + ": with Flyway the key takes a"
                        + " table name without a schema; Flyway keeps its history in the schema of the connection");
            }
            configuration.table(t.historyTable());
        }
        if (lister != null) {
            listFromTheApplicationLayer(configuration, lister, t);
        }
        return configuration.load();
    }

    /** The key that named the history table of {@code t}, as the migration extension reads it. */
    private static String tableKey(MigrationTarget t) {
        return "default".equals(t.dataSourceName()) ? "vidocq.migration.table"
                : "vidocq.migration." + t.dataSourceName() + ".table";
    }

    /**
     * What lists the files of the application's modules, or {@code null} in a class-path launch: the modules of the
     * application layer, or, in a launch with one layer such as a jlink image, those of the application module's
     * layer. An image has no directory entry, so Flyway's scanner, which asks for the directory first, finds no
     * migration there either (BUG-20261115-02).
     */
    private static Function<String, List<String>> currentLister() {
        return ApplicationLayer.home()
                .<Function<String, List<String>>>map(layer -> directory -> ApplicationLayer.list(layer, directory))
                .orElse(null);
    }

    private static List<MigrationInfo.Migration> migrations(org.flywaydb.core.api.MigrationInfo[] infos) {
        return Arrays.stream(infos)
                .map(i -> new MigrationInfo.Migration(
                        i.getVersion() == null ? "" : i.getVersion().getVersion(),
                        i.getDescription(),
                        i.getType() == null ? "" : String.valueOf(i.getType()),
                        instant(i.getInstalledOn()),
                        i.getState() == null ? "" : i.getState().getDisplayName()))
                .toList();
    }

    private static String instant(Date installedOn) {
        return installedOn == null ? "" : installedOn.toInstant().toString();
    }

    /** The version after the migration: the new one, else the one the schema was already at. */
    static String version(MigrateResult r) {
        if (r.targetSchemaVersion != null) {
            return r.targetSchemaVersion;
        }
        return r.initialSchemaVersion != null ? r.initialSchemaVersion : "(none)";
    }

    private static void listFromTheApplicationLayer(FluentConfiguration configuration,
                                                    Function<String, List<String>> lister, MigrationTarget t) {
        Location[] locations = configuration.getLocations();
        if (!Arrays.stream(locations).allMatch(CoreLocationPrefix::isClassPath)) {
            LOG.log(System.Logger.Level.WARNING, "Datasource " + t.dataSourceName() + ": the locations "
                    + Arrays.toString(locations) + " are not all classpath:, so Flyway scans them itself, and its"
                    + " scanner cannot list the classpath: ones in the application layer");
            return;
        }
        ApplicationLayerMigrations migrations = new ApplicationLayerMigrations(locations, lister,
                configuration.getClassLoader(), configuration.getEncoding(),
                configuration.getSqlMigrationSuffixes(), configuration.isFailOnMissingLocations());
        configuration.resourceProvider(migrations).javaMigrationClassProvider(migrations);
    }

    /** The context class loader, the application's; the extension's own when there is none. */
    static ClassLoader applicationLoader() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return context != null ? context : FlywaySchemaMigrator.class.getClassLoader();
    }
}
