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

import io.vidocq.runtime.extensions.essentials.migration.MigrationResult;
import io.vidocq.runtime.extensions.essentials.migration.MigrationTarget;
import io.vidocq.runtime.extensions.essentials.migration.SchemaMigrator;
import io.vidocq.runtime.spi.ApplicationLayer;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;

/**
 * VDSMLT, the Vidocq light schema migration tool: a {@link SchemaMigrator} that applies versioned SQL scripts with
 * nothing but {@code java.sql}.
 */
public final class VdsmltSchemaMigrator implements SchemaMigrator {

    private static final String DEFAULT_LOCATION = "classpath:db/migration";
    private static final Duration LOCK_RETRY = Duration.ofMillis(500);
    private static final Duration LOCK_GIVE_UP = Duration.ofSeconds(60);

    private final Duration lockRetry;
    private final Duration lockGiveUp;

    /** Called by the {@link java.util.ServiceLoader}: asks again for a held lock every 500 ms, for 60 s. */
    public VdsmltSchemaMigrator() {
        this(LOCK_RETRY, LOCK_GIVE_UP);
    }

    /** With the lock wait given, for the tests. */
    VdsmltSchemaMigrator(Duration lockRetry, Duration lockGiveUp) {
        this.lockRetry = lockRetry;
        this.lockGiveUp = lockGiveUp;
    }

    @Override
    public String engine() {
        return "vdsmlt";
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
     * @param lister the files under a directory of the application layer, or {@code null} without a layer, where
     *               the loader's directories are scanned
     * @param loader the loader the scripts are read and the JDBC drivers are found with
     */
    MigrationResult migrate(MigrationTarget t, Function<String, List<String>> lister, ClassLoader loader) {
        List<Script> scripts = ScriptLocations.find(locations(t), t.failOnMissingLocations(), lister, loader);
        return new MigrationRun(t, new HistoryTable(t.historyTable()), scripts, loader, lockRetry, lockGiveUp)
                .migrate();
    }

    private static List<String> locations(MigrationTarget t) {
        return t.locations().isEmpty() ? List.of(DEFAULT_LOCATION) : t.locations();
    }

    /**
     * What lists the files of the application's modules, or {@code null} in a class-path launch: the modules of the
     * application layer, or, in a launch with one layer such as a jlink image, those of the application module's
     * layer. Neither lists a directory through its class loader.
     */
    private static Function<String, List<String>> currentLister() {
        return ApplicationLayer.home()
                .<Function<String, List<String>>>map(layer -> directory -> ApplicationLayer.list(layer, directory))
                .orElse(null);
    }

    /** The context class loader, the application's; the extension's own when there is none. */
    static ClassLoader applicationLoader() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return context != null ? context : VdsmltSchemaMigrator.class.getClassLoader();
    }
}
