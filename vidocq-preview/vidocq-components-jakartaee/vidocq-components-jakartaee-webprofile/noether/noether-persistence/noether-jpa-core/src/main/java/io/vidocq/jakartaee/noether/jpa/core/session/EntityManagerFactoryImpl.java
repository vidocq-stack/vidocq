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
package io.vidocq.jakartaee.noether.jpa.core.session;

import io.vidocq.jakartaee.noether.jpa.core.bootstrap.UnitSettings;
import io.vidocq.jakartaee.noether.jpa.core.bootstrap.BeanValidation;
import io.vidocq.jakartaee.noether.jpa.core.jdbc.ConnectionSource;
import io.vidocq.jakartaee.noether.jpa.core.flush.Dialects;
import io.vidocq.jakartaee.noether.jpa.core.flush.EntityLoader;
import io.vidocq.jakartaee.noether.jpa.core.flush.FlushEngine;
import io.vidocq.jakartaee.noether.jpa.core.flush.Locks;
import io.vidocq.jakartaee.noether.jpa.core.generation.AllocationConnection;
import io.vidocq.jakartaee.noether.jpa.core.generation.IdGenerators;
import io.vidocq.jakartaee.noether.jpa.core.mapping.MappedEntity;
import io.vidocq.jakartaee.noether.jpa.core.mapping.MappedUnit;
import io.vidocq.jakartaee.noether.jpa.core.query.NamedQueries;
import io.vidocq.jakartaee.noether.jpa.dialect.Dialect;
import jakarta.persistence.Cache;
import jakarta.persistence.EntityGraph;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.EntityTransaction;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.PersistenceUnitTransactionType;
import jakarta.persistence.PersistenceUnitUtil;
import jakarta.persistence.Query;
import jakarta.persistence.SchemaManager;
import jakarta.persistence.SynchronizationType;
import jakarta.persistence.TypedQueryReference;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.metamodel.Metamodel;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The {@link EntityManagerFactory} of a resource-local persistence unit. Thread-safe and lock-free: its state is
 * immutable but for the open flag and the set of transactions still active, which are rolled back when it closes.
 */
public final class EntityManagerFactoryImpl implements EntityManagerFactory {

    private final UnitSettings settings;
    private final BeanValidation.Validator validator;
    private final ConnectionSource connections;
    /** Where the table generators allocate (BUG-20261111-04): see {@code ConnectionSources.allocations}. */
    private final AllocationConnection allocations;
    private final MappedUnit mapping;
    private final AtomicReference<FlushEngine> flushEngine = new AtomicReference<>();
    private final AtomicReference<IdGenerators> idGenerators = new AtomicReference<>();
    private final int batchSize;
    private final int fetchBatchSize;
    private final SecondLevelCache cache;
    private final jakarta.persistence.CacheRetrieveMode cacheRetrieveMode;
    private final jakarta.persistence.CacheStoreMode cacheStoreMode;
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final Set<ResourceLocalTransaction> activeTransactions = ConcurrentHashMap.newKeySet();
    private final NamedQueries namedQueries;
    private final io.vidocq.jakartaee.noether.jpa.core.query.QueryPlans queryPlans = new io.vidocq.jakartaee.noether.jpa.core.query.QueryPlans();
    private final Metamodel metamodel;
    private final EntityGraphs entityGraphs;
    private final io.vidocq.jakartaee.noether.jpa.core.bootstrap.SchemaGeneration schemaGeneration;
    /** The description of the unit for tools, built on the first {@code unwrap(UnitDescription.class)}. */
    private final AtomicReference<io.vidocq.jakartaee.noether.jpa.core.spi.UnitDescription> description = new AtomicReference<>();

    /**
     * The open factories, for {@code PersistenceUtil} (§7.12), which asks the providers without a unit; weakly held, a
     * factory never closed does not stay for it.
     */
    private static final Set<EntityManagerFactoryImpl> OPEN_FACTORIES = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    /**
     * §7.12: the load state of the attribute {@code attributeName} of {@code entity}, an instance of an entity of an open
     * factory: {@code NOT_LOADED} for a LAZY collection not loaded yet, else {@code LOADED}; {@code UNKNOWN} for an
     * object no open factory maps. Reads no row.
     */
    public static jakarta.persistence.spi.LoadState loadState(Object entity, String attributeName) {
        if (entity == null) return jakarta.persistence.spi.LoadState.UNKNOWN;
        List<EntityManagerFactoryImpl> open;
        synchronized (OPEN_FACTORIES) {
            open = List.copyOf(OPEN_FACTORIES);
        }
        for (EntityManagerFactoryImpl factory : open) {
            Optional<jakarta.persistence.spi.LoadState> state = factory.loadStateOf(entity, attributeName);
            if (state.isPresent()) return state.get();
        }
        return jakarta.persistence.spi.LoadState.UNKNOWN;
    }

    /** {@link #loadState} as this factory knows it: empty when it is closed, or maps neither the entity nor the attribute. */
    private Optional<jakarta.persistence.spi.LoadState> loadStateOf(Object entity, String attributeName) {
        Optional<MappedEntity> type = isOpen() ? mapping.entity(entity.getClass()) : Optional.empty();
        if (type.isEmpty()) return Optional.empty();
        if (attributeName == null) return Optional.of(loadState(new UnitUtil(mapping).isLoaded(entity)));
        if (UnitUtil.index(type.get(), attributeName) < 0) return Optional.empty();
        return Optional.of(loadState(new UnitUtil(mapping).isLoaded(entity, attributeName)));
    }

    private static jakarta.persistence.spi.LoadState loadState(boolean loaded) {
        return loaded ? jakarta.persistence.spi.LoadState.LOADED : jakarta.persistence.spi.LoadState.NOT_LOADED;
    }

    public EntityManagerFactoryImpl(UnitSettings settings, ConnectionSource connections, ConnectionSource allocations,
            MappedUnit mapping, BeanValidation.Validator validator) {
        this.settings = settings;
        this.validator = validator;
        this.connections = connections;
        this.allocations = new AllocationConnection(allocations);
        this.mapping = mapping;
        this.cache = new SecondLevelCache(mapping, settings.sharedCacheMode(),
            positiveInteger(settings, CACHE_MAX_ENTITIES, SecondLevelCache.DEFAULT_MAX_STATES));
        this.cacheRetrieveMode = settings.cacheRetrieveMode();
        this.cacheStoreMode = settings.cacheStoreMode();
        this.namedQueries = new NamedQueries(mapping);
        this.metamodel = new io.vidocq.jakartaee.noether.jpa.core.model.build.RuntimeMetamodel(mapping.model(), mapping.source(),
            mapping.loader());
        this.entityGraphs = new EntityGraphs(metamodel, mapping.source(), mapping.loader());
        this.batchSize = batchSize(settings);
        this.fetchBatchSize = fetchBatchSize(settings);
        schemaGeneration = new io.vidocq.jakartaee.noether.jpa.core.bootstrap.SchemaGeneration(settings, connections, mapping, this::checkOpen);
        OPEN_FACTORIES.add(this);
    }

    /** The batch size the unit sets, checked when the factory is created rather than at the first flush. */
    private static int batchSize(UnitSettings settings) {
        return positiveInteger(settings, BATCH_SIZE, DEFAULT_BATCH_SIZE);
    }

    /** The value of {@code property}, {@code byDefault} when the unit does not set it; refused unless it is positive. */
    private static int positiveInteger(UnitSettings settings, String property, int byDefault) {
        String value = settings.string(property);
        if (value == null || value.isBlank()) {
            return byDefault;
        }
        try {
            int size = Integer.parseInt(value.strip());
            if (size < 1) {
                throw new NumberFormatException("not positive");
            }
            return size;
        } catch (NumberFormatException e) {
            throw new PersistenceException("The property " + property + " must be a positive integer, not '" + value + "'", e);
        }
    }

    /**
     * The most entity states the shared cache holds (BUG-20261214-13), {@value SecondLevelCache#DEFAULT_MAX_STATES} by
     * default: an entity counts once in each cached graph that holds it, its own and those of the entities that reach it
     * through a loaded association. Past them the cache evicts the graphs read least recently.
     */
    public static final String CACHE_MAX_ENTITIES = "io.vidocq.noether.jpa.cache.max-entities";

    /** The batch size of the flush, {@value #DEFAULT_BATCH_SIZE} unless the unit sets {@value #BATCH_SIZE}. */
    public static final String BATCH_SIZE = "io.vidocq.noether.jpa.jdbc.batch-size";
    private static final int DEFAULT_BATCH_SIZE = 50;

    /** Bounded read batching, independent of JDBC write batching; one disables grouping. */
    public static final String FETCH_BATCH_SIZE = "io.vidocq.noether.jpa.fetch.batch-size";

    private static int fetchBatchSize(UnitSettings settings) {
        String value = settings.string(FETCH_BATCH_SIZE);
        if (value == null) return 16;
        try {
            int size = Integer.parseInt(value.strip());
            if (size >= 1 && size <= 256) return size;
        } catch (NumberFormatException _) {
            // Report the provider property rather than an implementation parsing exception.
        }
        throw new PersistenceException("The property " + FETCH_BATCH_SIZE + " must be an integer from 1 to 256, not '" + value + "'");
    }

    /**
     * The flush engine of the factory, created at first use with the dialect of the database behind
     * {@code connection} (or the one the unit names), then shared by every entity manager.
     */
    FlushEngine flushEngine(Connection connection) {
        FlushEngine engine = flushEngine.get();
        if (engine == null) {
            ClassLoader loader = settings.definition().classLoader() != null ? settings.definition().classLoader()
                : Thread.currentThread().getContextClassLoader();
            Dialect dialect = Dialects.resolve(connection, settings.string(Dialects.PROPERTY), loader);
            FlushEngine created = new FlushEngine(dialect, batchSize);
            engine = flushEngine.compareAndExchange(null, created);
            if (engine == null) {
                engine = created;
            }
        }
        return engine;
    }

    /** The identifier generators of the factory, created at first use with the dialect of the flush engine. */
    IdGenerators idGenerators(Connection connection) {
        IdGenerators generators = idGenerators.get();
        if (generators == null) {
            IdGenerators created = new IdGenerators(flushEngine(connection).dialect(), allocations, mapping::identifier);
            generators = idGenerators.compareAndExchange(null, created);
            if (generators == null) {
                generators = created;
            }
        }
        return generators;
    }

    /** The locks of §3.5, rendered by the dialect of the flush engine. */
    Locks locks(Connection connection) {
        return new Locks(flushEngine(connection));
    }

    /** Builds managed instances from rows, with the dialect and SQL of the flush engine. */
    EntityLoader loader(Connection connection) {
        return new EntityLoader(flushEngine(connection), mapping(), fetchBatchSize);
    }

    /** The mapped persistence unit: entity model, generated access and binders. */
    public MappedUnit mapping() {
        return mapping;
    }

    /** The query strings this factory has parsed and translated, reused by its entity managers. */
    io.vidocq.jakartaee.noether.jpa.core.query.QueryPlans queryPlans() {
        return queryPlans;
    }

    UnitSettings settings() {
        return settings;
    }

    BeanValidation.Validator validator() {
        return validator;
    }

    /** The cache modes of the unit, which each entity manager starts with. */
    jakarta.persistence.CacheRetrieveMode cacheRetrieveMode() {
        return cacheRetrieveMode;
    }

    jakarta.persistence.CacheStoreMode cacheStoreMode() {
        return cacheStoreMode;
    }

    SecondLevelCache cache() {
        return cache;
    }

    /** Where the connections of the unit come from: its data source, its pool, or the driver (decision D7). */
    ConnectionSource connections() {
        return connections;
    }

    void register(ResourceLocalTransaction transaction) {
        activeTransactions.add(transaction);
    }

    void unregister(ResourceLocalTransaction transaction) {
        activeTransactions.remove(transaction);
    }

    /** The resource-local transactions begun on this factory and not ended yet, which it rolls back when closed. */
    int activeTransactionCount() {
        return activeTransactions.size();
    }

    private void checkOpen() {
        if (!open.get()) {
            throw new IllegalStateException("The EntityManagerFactory of persistence unit " + settings.unitName() + " is closed");
        }
    }

    @Override
    public EntityManager createEntityManager() {
        return createEntityManager(Map.of());
    }

    @Override
    public EntityManager createEntityManager(Map<?, ?> map) {
        checkOpen();
        return new EntityManagerImpl(this, map);
    }

    @Override
    public EntityManager createEntityManager(SynchronizationType synchronizationType) {
        return createEntityManager(synchronizationType, Map.of());
    }

    /** §7.3: a synchronization type only makes sense for JTA entity managers. */
    @Override
    public EntityManager createEntityManager(SynchronizationType synchronizationType, Map<?, ?> map) {
        checkOpen();
        java.util.Objects.requireNonNull(synchronizationType, "synchronizationType");
        if (settings.transactionType() == PersistenceUnitTransactionType.JTA) {
            return new EntityManagerImpl(this, map, synchronizationType);
        }
        throw new IllegalStateException("The persistence unit " + settings.unitName()
            + " is resource-local: a synchronization type only applies to JTA entity managers");
    }

    @Override
    public CriteriaBuilder getCriteriaBuilder() {
        checkOpen();
        return new io.vidocq.jakartaee.noether.jpa.core.query.CriteriaBuilderImpl(metamodel);
    }

    @Override
    public Metamodel getMetamodel() {
        checkOpen();
        return metamodel;
    }

    @Override
    public boolean isOpen() {
        return open.get();
    }

    /** Closing rolls back the transactions left active and makes every entity manager of the factory closed. */
    @Override
    public void close() {
        if (!open.compareAndSet(true, false)) {
            throw new IllegalStateException("The EntityManagerFactory of persistence unit " + settings.unitName() + " is already closed");
        }
        OPEN_FACTORIES.remove(this);
        for (ResourceLocalTransaction transaction : activeTransactions) {
            try {
                transaction.abandon();
            } catch (RuntimeException e) {
                // one failed release must not keep the others from being rolled back
                System.getLogger(EntityManagerFactoryImpl.class.getName()).log(System.Logger.Level.WARNING,
                    "Unable to release a transaction of persistence unit " + settings.unitName(), e);
            }
        }
        // after the transactions: their connections are back in the pool (or closed) before it closes
        try {
            try {
                allocations.close(); // the connection the table generators keep, before its pool closes
            } finally {
                connections.close();
            }
        } finally {
            validator.close();
        }
    }

    /**
     * Takes, when the factory starts, the connection its table generators allocate on (BUG-20261214-12): the
     * transactions of the unit hold none of the pool yet.
     */
    public void reserveAllocations() {
        allocations.reserve();
    }

    @Override
    public String getName() {
        return settings.unitName();
    }

    @Override
    public Map<String, Object> getProperties() {
        checkOpen();
        return settings.properties();
    }

    @Override
    public Cache getCache() {
        checkOpen();
        return cache;
    }

    @Override
    public PersistenceUnitUtil getPersistenceUnitUtil() {
        checkOpen();
        return new UnitUtil(mapping());
    }

    @Override
    public PersistenceUnitTransactionType getTransactionType() {
        return settings.transactionType();
    }

    @Override
    public SchemaManager getSchemaManager() {
        checkOpen();
        return schemaGeneration;
    }

    @Override
    public void addNamedQuery(String name, Query query) {
        checkOpen();
        namedQueries.add(name, query);
    }

    /** The named queries of the unit, declared and added. */
    NamedQueries namedQueries() {
        return namedQueries;
    }

    @Override
    public <T> T unwrap(Class<T> cls) {
        checkOpen();
        if (cls == io.vidocq.jakartaee.noether.jpa.core.spi.UnitDescription.class) {
            return cls.cast(description.updateAndGet(built -> built != null ? built
                : io.vidocq.jakartaee.noether.jpa.core.bootstrap.UnitDescriptions.of(settings.unitName(), mapping)));
        }
        if (cls == io.vidocq.jakartaee.noether.jpa.core.spi.SchemaScripts.class) {
            return cls.cast(schemaGeneration);
        }
        if (cls.isInstance(this)) {
            return cls.cast(this);
        }
        throw new PersistenceException("Unsupported unwrap type " + cls.getName());
    }

    @Override
    public <T> void addNamedEntityGraph(String graphName, EntityGraph<T> entityGraph) {
        checkOpen();
        entityGraphs.add(graphName, entityGraph);
    }

    @Override
    public <R> Map<String, TypedQueryReference<R>> getNamedQueries(Class<R> resultType) {
        checkOpen();
        return namedQueries.references(resultType);
    }

    @Override
    public <E> Map<String, EntityGraph<? extends E>> getNamedEntityGraphs(Class<E> entityType) {
        checkOpen();
        return entityGraphs.typed(entityType);
    }

    EntityGraphs entityGraphs() {
        return entityGraphs;
    }

    @Override
    public void runInTransaction(Consumer<EntityManager> work) {
        callInTransaction(em -> {
            work.accept(em);
            return null;
        });
    }

    /** A new entity manager, in a new transaction committed on success and rolled back on any failure, then closed. */
    @Override
    public <R> R callInTransaction(Function<EntityManager, R> work) {
        checkOpen();
        try (EntityManager em = createEntityManager()) {
            EntityTransaction transaction = em.getTransaction();
            transaction.begin();
            R result;
            try {
                result = work.apply(em);
            } catch (RuntimeException | Error failure) { // NOSONAR java:S1181 - cleans up, then rethrows the very same failure, Error included
                if (transaction.isActive()) {
                    try {
                        transaction.rollback();
                    } catch (RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                throw failure;
            }
            if (transaction.isActive()) {
                commitOrRollBack(transaction);
            } else if (!isOpen()) {
                // the factory was closed meanwhile and rolled the work back: that is not a success
                throw new IllegalStateException("The EntityManagerFactory was closed during the transaction, which was rolled back");
            }
            return result;
        }
    }

    /**
     * Commits {@code transaction}. A commit that fails without ending the transaction must not leave it, and its
     * connection, behind: the guard rolls it back, and a failure of that rollback is added to the commit's.
     */
    static void commitOrRollBack(EntityTransaction transaction) {
        try (RollbackUnlessCommitted guard = new RollbackUnlessCommitted(transaction)) {
            transaction.commit();
            guard.committed();
        }
    }

    /** Rolls back a transaction still active when it is closed before its commit completed. */
    private static final class RollbackUnlessCommitted implements AutoCloseable {

        private final EntityTransaction transaction;
        private boolean committed;

        RollbackUnlessCommitted(EntityTransaction transaction) {
            this.transaction = transaction;
        }

        void committed() {
            committed = true;
        }

        @Override
        public void close() {
            if (!committed && transaction.isActive()) {
                transaction.rollback();
            }
        }
    }
}
