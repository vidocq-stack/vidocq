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
package io.vidocq.runtime.extensions.jakartaee.mansart.data;

import io.vidocq.jakartaee.mansart.data.core.EntityModels;
import io.vidocq.jakartaee.mansart.data.dialect.DialectFactory;
import io.vidocq.jakartaee.mansart.data.dialect.EntityModel;
import io.vidocq.runtime.extensions.jakartaee.mansart.data.live.MansartDataCatalogue;
import io.vidocq.runtime.extensions.jakartaee.mansart.data.live.MansartDataLive;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.report.StartupReportContext;
import io.vidocq.runtime.spi.report.StartupReportContributor;
import io.vidocq.runtime.spi.report.StartupReportSection;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.report.Verbosity;
import jakarta.data.repository.Repository;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Glue between Vidocq lifecycle and the Mansart Jakarta Data 1.0 stack.
 *
 * <p>This extension does <b>not</b> register the {@code mansart-data-cdi} BCE — Vauban picks it
 * up via the standard CDI 4.1 ServiceLoader contract
 * ({@code META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension}).
 * Instead, it does three things at {@code onStart}:
 *
 * <ol>
 *   <li><b>Fail-fast connectivity check</b>: opens a connection from the {@link DataSource} the repositories use, the
 *       {@code @Default} one or those their {@code dataStore} names, and immediately closes it. A misconfigured JDBC URL or unreachable
 *       database surfaces here at boot, not on the first user request.</li>
 *   <li><b>Repository inventory log</b>: walks the {@link BeanManager} and prints the
 *       {@code @Repository} interfaces that have been wired, so an operator can confirm at a
 *       glance that the APT generation + BCE discovery actually fired.</li>
 *   <li><b>Catalogue</b>: reads those repositories and, through {@link EntityModels#of}, the model Mansart uses for
 *       each primary entity, once, into a {@link MansartDataCatalogue} of names and texts, when it is first asked
 *       for — by the dev console, or by a startup report in dev or at {@code detailed}; a production boot reports the
 *       number of repositories and never reads it. It is the
 *       {@code mansart-data} section of the startup report, and the {@code vidocq-runtime-mansart-data-extension-dev}
 *       companion, which only {@code vidocq:dev} adds, shows it live from {@link MansartDataLive}. An entity whose
 *       model cannot be read raises {@value #ANOMALY}; nothing here fails the boot or opens a connection.</li>
 * </ol>
 *
 * <p>The connectivity check is opt-out via {@code vidocq.data.checkOnStart=false} for tests or
 * deployments that boot before the database is reachable (typical migration pipelines).
 *
 * <p>Priority {@code 300} — runs after the pool extension (200) which publishes the
 * {@code DataSource}, but before any HTTP transport (Cassini at 500) so a broken database
 * configuration aborts the boot before exposing a port.
 */
public final class MansartDataIntegrationExtension implements VidocqExtension, StartupReportContributor {

    private static final System.Logger LOG =
            System.getLogger(MansartDataIntegrationExtension.class.getName());

    private static final String P_CHECK_ON_START = "vidocq.data.checkOnStart";
    private static final String P_POOL_URL = "vidocq.pool.url";
    private static final String METHOD = "method";
    private static final String METHODS = "methods";

    /** The sub-protocol of a JDBC URL: letters, digits, {@code .}, {@code _} or {@code -} after {@code jdbc:}. */
    private static final Pattern SUB_PROTOCOL = Pattern.compile("(?i)jdbc:([a-z0-9._-]+):");

    /** An entity whose model Mansart could not build. */
    static final String ANOMALY = "MANSART-DATA-001";

    static final String HINT =
            "Check its mapping annotations; Mansart could not build its model, so its repositories may fail too.";

    /** The catalogue of this boot, {@code null} before {@code onStart} and after {@code onStop}. */
    private final AtomicReference<MansartDataCatalogue> catalogue = new AtomicReference<>();

    /** Why there is no catalogue although {@code onStart} ran: the class of the exception; {@code null} otherwise. */
    private volatile String unavailable;

    /**
     * What {@code onStart} found, to build the catalogue from when it is asked for: {@code null} before
     * {@code onStart}, after {@code onStop}, and once the catalogue is built.
     */
    private final AtomicReference<Pending> pending = new AtomicReference<>();

    /** The repositories {@code onStart} found, and how to read an entity's model. */
    private record Pending(List<Class<?>> repositories, Function<Class<?>, EntityModel<?>> models) {}

    @Override
    public String name() {
        return "mansart-data";
    }

    @Override
    public String id() {
        return "mansart-data";
    }

    @Override
    public String title() {
        return "Mansart Data";
    }

    @Override
    public int priority() {
        return 300;
    }

    @Override
    public void onStart(ExtensionContext context) {
        BeanManager bm = context.beanManager();

        if (Boolean.TRUE.equals(context.config().getValue(P_CHECK_ON_START, Boolean.class, Boolean.TRUE))) {
            checkDataSourcesReachable(bm, context.config().getValue(P_POOL_URL).isPresent());
        }
        start(() -> beanClasses(bm), EntityModels::of);
    }

    /**
     * Finds the repositories among {@code beanClasses}, logs them and publishes the repository interfaces for the
     * {@code -dev} panel's actions; never throws, the boot never fails for it, not even when listing the beans or
     * reading their interfaces does. The catalogue, which reads every repository method and entity model by
     * reflection, is built only when it is asked for: by the dev console, or by a startup report in dev or at
     * {@code detailed} — never in a production boot. Visible for tests.
     */
    void start(Supplier<Iterable<Class<?>>> beanClasses, Function<Class<?>, EntityModel<?>> models) {
        List<Class<?>> repositories;
        try {
            repositories = CatalogueBuilder.repositoryInterfaces(beanClasses.get());
        } catch (RuntimeException | LinkageError failure) {
            catalogue.set(null);
            unavailable = failure.getClass().getName();
            MansartDataLive.clear();
            LOG.log(System.Logger.Level.WARNING, "Mansart Data: the repositories could not be listed", failure);
            return;
        }
        logRepositoryInventory(repositories);
        catalogue.set(null);
        unavailable = null;
        pending.set(new Pending(List.copyOf(repositories), models));
        MansartDataLive.publishRepositories(repositories);
        MansartDataLive.publishSource(this::catalogueOnDemand);
    }

    /** The catalogue, built from what {@code onStart} found the first time it is asked for; {@code null} without. */
    synchronized MansartDataCatalogue catalogueOnDemand() {
        Pending found = pending.get();
        if (catalogue.get() == null && found != null) {
            pending.set(null);
            catalogue(found.repositories(), found.models());
        }
        return catalogue.get();
    }

    /** Builds the catalogue with the limits of the spec, keeps it and publishes it. Visible for tests. */
    void catalogue(List<Class<?>> repositories, Function<Class<?>, EntityModel<?>> models) {
        catalogue(repositories, models, CatalogueBuilder.DEFAULT);
    }

    /** Builds the catalogue, keeps it and publishes it; never throws: the boot never fails for it. Visible for tests. */
    void catalogue(List<Class<?>> repositories, Function<Class<?>, EntityModel<?>> models, CatalogueBuilder builder) {
        try {
            MansartDataCatalogue built = builder.build(repositories, models);
            catalogue.set(built);
            unavailable = null;
            MansartDataLive.publish(built);
        } catch (RuntimeException | LinkageError failure) {
            catalogue.set(null);
            unavailable = failure.getClass().getName();
            MansartDataLive.clear();
            LOG.log(System.Logger.Level.WARNING, "Mansart Data: the catalogue could not be built", failure);
        }
    }

    @Override
    public void onStop() {
        // First: a dev console poll from now on reads no catalogue.
        MansartDataLive.clear();
        catalogue.set(null);
        unavailable = null;
        pending.set(null);
    }

    /**
     * The catalogue, from memory: the summary, then at {@link Verbosity#DETAILED} a row per entity and per repository,
     * then one {@value #ANOMALY} per entity whose model could not be read, at every verbosity.
     */
    @Override
    public void contribute(StartupReportContext context, StartupReportSection section) {
        Pending found = pending.get();
        if (found != null && context.launchMode() != LaunchMode.DEV && context.verbosity() != Verbosity.DETAILED) {
            // A production boot: the repositories only, without reading their methods and entities.
            section.summary(count(found.repositories().size(), "repository", "repositories"));
            return;
        }
        MansartDataCatalogue read = catalogueOnDemand();
        if (read == null) {
            String why = unavailable;
            section.summary(why == null ? "no catalogue: the extension did not start" : "no catalogue (" + why + ")");
            return;
        }
        section.summary(count(read.entityCount(), "entity", "entities") + ", "
                + count(read.repositoryCount(), "repository", "repositories") + ", "
                + count(read.methodCount(), METHOD, METHODS));
        if (context.verbosity() == Verbosity.DETAILED) {
            detailedRows(read, section);
        }
        for (MansartDataCatalogue.Entity entity : read.entities()) {
            if (entity.failure() != null) {
                section.anomaly(ANOMALY, "The model of entity " + entity.className() + " could not be read ("
                        + entity.failure() + ")", HINT);
            }
        }
    }

    /** The rows of {@link Verbosity#DETAILED}: one per entity, then one per repository. */
    private static void detailedRows(MansartDataCatalogue read, StartupReportSection section) {
        for (MansartDataCatalogue.Entity entity : read.entities()) {
            section.row(entity.name(), entity.failure() == null
                    ? entity.table() + ", " + count(entity.columns().size(), "column", "columns")
                    : "model unavailable (" + entity.failure() + ")");
        }
        if (read.moreEntities() > 0) {
            section.row("more entities", "and " + read.moreEntities() + " more");
        }
        for (MansartDataCatalogue.Repository repository : read.repositories()) {
            if (repository.entityClassName() != null) {
                section.row(repository.name(), repository.entityName() + ", "
                        + count(repository.methodCount(), METHOD, METHODS));
            }
        }
        for (MansartDataCatalogue.Repository repository : read.otherRepositories()) {
            section.row(repository.name(),
                    "no primary entity, " + count(repository.methodCount(), METHOD, METHODS));
        }
        if (read.moreRepositories() > 0) {
            section.row("more repositories", "and " + read.moreRepositories() + " more");
        }
    }

    private static String count(int n, String one, String many) {
        return n + " " + (n == 1 ? one : many);
    }

    /**
     * Opens a connection of the databases the repositories use: the default one when a repository uses it, otherwise
     * each one they name. An application with named datasources only has a default {@code DataSource} bean all the
     * same, the one of the pool extension, which fails when it is asked for a connection (BUG-20261204-52).
     */
    private static void checkDataSourcesReachable(BeanManager bm, boolean defaultPool) {
        Set<Bean<?>> dsBeans = bm.getBeans(DataSource.class, AnyLiteral.INSTANCE);
        if (dsBeans.isEmpty()) {
            throw new IllegalStateException(
                    "Mansart Data extension is enabled but no DataSource bean is exposed by CDI. "
                            + "Either deploy the mansart-pool extension with vidocq.pool.url, or "
                            + "publish your own @Produces DataSource.");
        }
        Set<String> stores = dataStores(bm);
        if (stores.contains(Repository.DEFAULT_DATA_STORE)) {
            checkReachable(bm, bm.getBeans(DataSource.class), "the configured DataSource");
        } else if (!stores.isEmpty()) {
            for (String store : stores) {
                Set<Bean<?>> named = bm.getBeans(DataSource.class, NamedLiteral.of(store));
                // A JNDI name, an XADataSource or a missing bean: Mansart resolves it at the first use, and names it.
                if (!named.isEmpty()) {
                    checkReachable(bm, named, "the DataSource of @Repository(dataStore = \"" + store + "\")");
                }
            }
        } else if (defaultPool || dsBeans.size() == 1) {
            // No repository yet: the default datasource is the one the first of them will use, unless the application
            // has named ones only.
            checkReachable(bm, bm.getBeans(DataSource.class), "the configured DataSource");
        }
    }

    /** The data stores the repositories name, in name order; none when the repositories cannot be listed. */
    private static Set<String> dataStores(BeanManager bm) {
        try {
            return CatalogueBuilder.dataStores(CatalogueBuilder.repositoryInterfaces(beanClasses(bm)));
        } catch (RuntimeException | LinkageError failure) {
            // start() lists them again, and reports it.
            LOG.log(System.Logger.Level.DEBUG, "Mansart Data: the data stores could not be listed", failure);
            return Set.of();
        }
    }

    private static void checkReachable(BeanManager bm, Set<Bean<?>> beans, String what) {
        DataSource ds = (DataSource) bm.getReference(
                bm.resolve(beans), DataSource.class, bm.createCreationalContext(null));
        try (Connection c = ds.getConnection()) {
            if (!c.isValid(2)) {
                throw new IllegalStateException("Mansart Data: " + what + " handed out an invalid connection on boot");
            }
            String missing = missingDialect(c.getMetaData(), ServiceLoader.load(DialectFactory.class));
            if (missing != null) {
                throw new IllegalStateException(missing);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Mansart Data: cannot reach " + what + " on boot", e);
        }
        LOG.log(System.Logger.Level.INFO, "Mansart Data: " + what + " is reachable");
    }

    /**
     * Why Mansart could not query the database {@code metaData} describes, with the dialects of {@code factories}, or
     * {@code null} when one of them supports it. Mansart picks the dialect at the first query: checked here, a
     * missing one fails the boot with what to add instead (BUG-20261030-10). Visible for tests.
     */
    static String missingDialect(DatabaseMetaData metaData, Iterable<DialectFactory> factories) throws SQLException {
        for (DialectFactory factory : factories) {
            if (factory.supports(metaData)) {
                return null;
            }
        }
        String product = metaData.getDatabaseProductName();
        String start = "Mansart Data: no SQL dialect for the database '" + product + "' ("
                + subProtocolOnly(metaData.getURL()) + ").";
        String artifact = DIALECTS.get(product == null ? "" : product.toLowerCase(Locale.ROOT));
        return artifact != null
                ? start + " Add io.vidocq.jakartaee.mansart:" + artifact + " to the application."
                : start + " Mansart Data supports H2 and PostgreSQL; another database needs a DialectFactory of its own"
                        + " (io.vidocq.jakartaee.mansart.data.dialect).";
    }

    /**
     * What an error message shows of a connection's URL: {@code jdbc:<sub-protocol>:…}, or {@code jdbc:…} when it has
     * no readable sub-protocol. A driver may hand back the URL as configured, user info, {@code ?password=} or
     * {@code ;password=} included, and the message reaches the console and every log store.
     */
    private static String subProtocolOnly(String url) {
        Matcher sub = url == null ? null : SUB_PROTOCOL.matcher(url);
        return sub != null && sub.lookingAt() ? "jdbc:" + sub.group(1) + ":…" : "jdbc:…";
    }

    /** The dialect artifact of each database Mansart supports, by lower-case product name. */
    private static final Map<String, String> DIALECTS =
            Map.of("h2", "mansart-data-dialect-h2", "postgresql", "mansart-data-dialect-postgresql");

    /**
     * The class of every bean. We cannot ask the BeanManager directly for an annotated type set without crossing CDI
     * Lite limits, so the repositories are picked among them.
     */
    private static List<Class<?>> beanClasses(BeanManager bm) {
        List<Class<?>> classes = new ArrayList<>();
        for (Bean<?> bean : bm.getBeans(Object.class, AnyLiteral.INSTANCE)) {
            Class<?> beanClass = bean.getBeanClass();
            if (beanClass != null) {
                classes.add(beanClass);
            }
        }
        return classes;
    }

    private static void logRepositoryInventory(List<Class<?>> repositories) {
        if (repositories.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING,
                    "Mansart Data: no @Repository interface discovered. "
                            + "Did the APT processor (mansart-data-processor) run on the application module?");
        } else {
            LOG.log(System.Logger.Level.INFO,
                    "Mansart Data: " + repositories.size() + " repository(ies) wired: "
                            + repositories.stream().map(Class::getName).toList());
        }
    }

    /** {@code @Any} qualifier literal — kept off the hot path. */
    private static final class AnyLiteral
            extends jakarta.enterprise.util.AnnotationLiteral<Any> implements Any {
        static final AnyLiteral INSTANCE = new AnyLiteral();
        private AnyLiteral() {}
    }
}
