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
package io.vidocq.runtime.extensions.jakartaee.noether.persistence;

import io.vidocq.jakartaee.mansart.transactions.jdbc.JtaDataSource;
import io.vidocq.jakartaee.noether.jpa.cdi.PersistenceUnitBootstrap;
import io.vidocq.jakartaee.noether.jpa.core.spi.ContainerFactories;
import io.vidocq.jakartaee.noether.jpa.core.spi.PersistenceDescriptors;
import io.vidocq.jakartaee.noether.jpa.core.spi.PersistenceDescriptors.UnitTransactions;
import io.vidocq.jakartaee.noether.jpa.core.spi.TransactionIntegration;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.literal.NamedLiteral;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceException;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.TransactionSynchronizationRegistry;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * How {@code noether-jpa-cdi} creates the factory of a persistence unit on Vidocq: the unit, as its
 * {@code META-INF/persistence.xml} or the {@code vidocq.persistence.*} keys declare it, with the data sources
 * {@link UnitDataSources} picks among the application's Mansart pools, and, for a JTA unit, the transaction bridge
 * {@code noether-jpa-cdi} hands over.
 *
 * <p>A JTA unit takes its pool through Mansart's {@link JtaDataSource}: within a transaction, the unit works on the
 * connection Mansart keeps for that transaction and that pool, the one a Mansart Data repository on the same pool
 * works on too. The pool is the bean itself, as Mansart Data takes it: the connection is kept per data source
 * instance.
 */
@Dependent
public class VidocqPersistenceUnitBootstrap implements PersistenceUnitBootstrap {

    private final Instance<DataSource> dataSources;
    private final Instance<TransactionManager> transactionManagers;
    private final Instance<TransactionSynchronizationRegistry> registries;

    @Inject
    public VidocqPersistenceUnitBootstrap(@Any Instance<DataSource> dataSources,
            Instance<TransactionManager> transactionManagers, Instance<TransactionSynchronizationRegistry> registries) {
        this.dataSources = dataSources;
        this.transactionManagers = transactionManagers;
        this.registries = registries;
    }

    @Override
    public EntityManagerFactory create(String unitName, TransactionIntegration transactions) {
        ClassLoader loader = loader();
        String name = unitName == null || unitName.isBlank() ? PersistenceDescriptors.defaultUnitName(loader)
                : unitName;
        UnitTransactions declared = PersistenceDescriptors.transactions(name, loader)
                .orElseThrow(() -> new PersistenceException("No META-INF/persistence.xml and no vidocq.persistence."
                        + name + ".* key declares the persistence unit " + name));
        Map<String, Object> properties = new HashMap<>(UnitDataSources.properties(name, declared,
                PersistenceDescriptors.hasJdbcUrl(name, loader), new Pools(),
                pool -> new JtaDataSource(pool, transactionBean(transactionManagers, TransactionManager.class, name),
                        transactionBean(registries, TransactionSynchronizationRegistry.class, name))));
        if (declared.jta()) {
            properties.put(TransactionIntegration.PROPERTY, transactions);
        }
        try {
            return ContainerFactories.create(name, loader, properties);
        } catch (RuntimeException e) {
            // The pool's error names no unit: a unit a vidocq.persistence.<unit>.* key declared, on the default pool,
            // is otherwise hard to tell from the one the persistence.xml declares (BUG-20261118-61).
            throw new PersistenceException("Persistence unit " + name + " (" + describe(declared, properties)
                    + ") could not start: " + e.getMessage(), e);
        }
    }

    /** How the unit meets transactions and which pool it takes, as {@link UnitDataSources} picked it. */
    static String describe(UnitTransactions declared, Map<String, ?> properties) {
        if (UnitDataSources.ownConnection(declared, properties)) {
            return "RESOURCE_LOCAL, on the connection of its own properties";
        }
        String pool = declared.jta() ? declared.jtaDataSourceName() : declared.nonJtaDataSourceName();
        return (declared.jta() ? "JTA" : "RESOURCE_LOCAL") + ", on "
                + (pool == null || pool.isBlank() ? "the default pool" : "the pool '" + pool.strip() + "'");
    }

    /** A bean of Mansart Transactions, which a JTA unit shares the connection of the transaction through. */
    private static <T> T transactionBean(Instance<T> beans, Class<T> type, String unit) {
        if (!beans.isResolvable()) {
            throw new PersistenceException("Persistence unit " + unit + " is JTA, and the application has no "
                    + type.getSimpleName() + " bean to share the connection of a transaction through: add the"
                    + " Mansart Transactions extension (`vidocq extension add transactions-mansart`), or make the"
                    + " unit RESOURCE_LOCAL");
        }
        return beans.get();
    }

    /** The loader the units are declared in: the thread context loader, or this module's. */
    static ClassLoader loader() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return loader != null ? loader : VidocqPersistenceUnitBootstrap.class.getClassLoader();
    }

    /** The application's Mansart pools, as CDI resolves them. */
    private final class Pools implements UnitDataSources.Lookup {
        @Override
        public Optional<DataSource> named(String name) {
            return resolve(dataSources.select(NamedLiteral.of(name)), "@Named(\"" + name + "\")");
        }

        @Override
        public Optional<DataSource> byDefault() {
            return resolve(dataSources.select(Default.Literal.INSTANCE), "@Default");
        }

        private static Optional<DataSource> resolve(Instance<DataSource> candidates, String qualifier) {
            if (candidates.isAmbiguous()) {
                throw new PersistenceException("Several javax.sql.DataSource beans are " + qualifier
                        + ": a persistence unit needs exactly one");
            }
            return candidates.isUnsatisfied() ? Optional.empty() : Optional.of(candidates.get());
        }
    }
}
