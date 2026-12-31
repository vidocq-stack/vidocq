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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.vidocq.jakartaee.noether.jpa.core.context.EntityKey;
import io.vidocq.jakartaee.noether.jpa.core.context.PersistenceContext;
import io.vidocq.jakartaee.noether.jpa.core.mapping.MappedEntity;
import io.vidocq.jakartaee.noether.jpa.core.mapping.MappedUnit;
import io.vidocq.jakartaee.noether.jpa.core.session.SecondLevelCacheTest.CacheEntry;
import io.vidocq.jakartaee.noether.jpa.core.session.SecondLevelCacheTest.CacheOwner;
import io.vidocq.jakartaee.noether.jpa.core.session.SecondLevelCacheTest.CacheTarget;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceConfiguration;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.SharedCacheMode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261214-13: the shared cache holds at most {@value EntityManagerFactoryImpl#CACHE_MAX_ENTITIES} entity states,
 * counting an entity once in each cached graph that includes it; past that it evicts the oldest graphs not read since
 * the eviction last passed them, an approximation of least recently read.
 * A commit that changes an entity evicts the graphs that hold it, and only those.
 */
class SecondLevelCacheBoundTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final MappedUnit MAPPING = MappedUnit.of(
        List.of(CacheEntry.class.getName(), CacheOwner.class.getName(), CacheTarget.class.getName()),
        SecondLevelCacheBoundTest.class.getClassLoader());

    private static long held(SecondLevelCache cache, Class<?> type, long first, long last) {
        return LongStream.rangeClosed(first, last).filter(id -> cache.contains(type, id)).count();
    }

    @Test
    void theCacheHoldsNoMoreEntityStatesThanItsBound() {
        SecondLevelCache cache = new SecondLevelCache(MAPPING, SharedCacheMode.ALL, 5);
        for (long id = 1; id <= 20; id++) {
            cache.store(new CacheEntry(id, "entry " + id), cache.generation());
        }
        assertThat(cache.heldStates()).isEqualTo(5);
        assertThat(held(cache, CacheEntry.class, 1, 20)).isEqualTo(5);
        assertThat(cache.contains(CacheEntry.class, 20L)).as("the last one stored").isTrue();
    }

    @Test
    void aGraphReadSinceItWasStoredIsEvictedAfterTheOthers() {
        SecondLevelCache cache = new SecondLevelCache(MAPPING, SharedCacheMode.ALL, 3);
        for (long id = 1; id <= 3; id++) {
            cache.store(new CacheEntry(id, "entry " + id), cache.generation());
        }
        MappedEntity entry = MAPPING.entity(CacheEntry.class).orElseThrow();
        assertThat(cache.restore(entry, 1L, new PersistenceContext())).isPresent();

        cache.store(new CacheEntry(4L, "entry 4"), cache.generation());

        assertThat(cache.contains(CacheEntry.class, 1L)).as("read").isTrue();
        assertThat(cache.contains(CacheEntry.class, 2L)).as("the oldest not read").isFalse();
        assertThat(cache.contains(CacheEntry.class, 3L)).isTrue();
        assertThat(cache.contains(CacheEntry.class, 4L)).isTrue();
    }

    @Test
    void aGraphLargerThanTheBoundIsNotStored() {
        SecondLevelCache cache = new SecondLevelCache(MAPPING, SharedCacheMode.ALL, 1);
        cache.store(new CacheEntry(1L, "kept"), cache.generation());

        cache.store(new CacheOwner(10L, new CacheTarget(11L, "target")), cache.generation()); // two entity states

        assertThat(cache.contains(CacheOwner.class, 10L)).isFalse();
        assertThat(cache.contains(CacheEntry.class, 1L)).isTrue();
        assertThat(cache.heldStates()).isEqualTo(1);
    }

    @Test
    void aCommitThatChangesAnEntityEvictsEveryGraphHoldingItAndNoOther() {
        SecondLevelCache cache = new SecondLevelCache(MAPPING, SharedCacheMode.ALL, 100);
        CacheTarget target = new CacheTarget(11L, "shared");
        cache.store(new CacheOwner(1L, target), cache.generation());
        cache.store(new CacheOwner(2L, target), cache.generation());
        cache.store(new CacheOwner(3L, new CacheTarget(12L, "other")), cache.generation());
        cache.store(target, cache.generation());
        cache.store(new CacheEntry(5L, "unrelated"), cache.generation());

        cache.publish(new SecondLevelCache.Publication(Map.of(), Set.of(new EntityKey(CacheTarget.class, 11L)),
            cache.generation()));

        assertThat(cache.contains(CacheOwner.class, 1L)).isFalse();
        assertThat(cache.contains(CacheOwner.class, 2L)).isFalse();
        assertThat(cache.contains(CacheTarget.class, 11L)).isFalse();
        assertThat(cache.contains(CacheOwner.class, 3L)).isTrue();
        assertThat(cache.contains(CacheEntry.class, 5L)).isTrue();
        assertThat(cache.heldStates()).isEqualTo(3);
    }

    @Test
    void aClassEvictionEvictsTheGraphsHoldingAnEntityOfThatClassAndNoOther() {
        SecondLevelCache cache = new SecondLevelCache(MAPPING, SharedCacheMode.ALL, 100);
        cache.store(new CacheOwner(1L, new CacheTarget(11L, "first")), cache.generation());
        cache.store(new CacheOwner(2L, null), cache.generation());
        cache.store(new CacheEntry(5L, "unrelated"), cache.generation());

        cache.evict(CacheTarget.class);

        assertThat(cache.contains(CacheOwner.class, 1L)).isFalse();
        assertThat(cache.contains(CacheOwner.class, 2L)).isTrue();
        assertThat(cache.contains(CacheEntry.class, 5L)).isTrue();
        assertThat(cache.heldStates()).isEqualTo(2);
        cache.evictAll();
        assertThat(cache.bookkeeping()).containsExactly(0, 0, 0);
    }

    @Test
    void concurrentStoresReadsEvictionsAndCommitsKeepTheBoundAndTheirCount() throws Exception {
        int bound = 40;
        SecondLevelCache cache = new SecondLevelCache(MAPPING, SharedCacheMode.ALL, bound);
        MappedEntity entry = MAPPING.entity(CacheEntry.class).orElseThrow();
        CountDownLatch start = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                futures.add(threads.submit(() -> {
                    start.await();
                    for (int i = 0; i < 2_000; i++) {
                        operate(cache, entry, ThreadLocalRandom.current());
                        assertThat(cache.heldStates()).isLessThanOrEqualTo(bound);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        }
        assertThat(cache.heldStates()).isLessThanOrEqualTo(bound);
        for (long id = 0; id < 100; id++) { // one by one: what is left counted is what the graphs still hold
            cache.evict(CacheEntry.class, id);
            cache.evict(CacheOwner.class, id);
        }
        for (long id = 0; id < 10; id++) {
            cache.evict(CacheTarget.class, 1_000 + id);
        }
        assertThat(cache.heldStates()).isZero();
        assertThat(cache.bookkeeping()).as("index, eviction order, graphs").containsExactly(0, 0, 0);
    }

    private static void operate(SecondLevelCache cache, MappedEntity entry, ThreadLocalRandom random) {
        long id = random.nextLong(100);
        switch (random.nextInt(5)) {
            case 0 -> cache.store(new CacheEntry(id, "entry"), cache.generation());
            case 1 -> cache.store(new CacheOwner(id, new CacheTarget(1_000 + id % 10, "target")), cache.generation());
            case 2 -> cache.restore(entry, id, new PersistenceContext());
            case 3 -> cache.evict(CacheEntry.class, id);
            default -> cache.publish(new SecondLevelCache.Publication(Map.of(),
                Set.of(new EntityKey(CacheTarget.class, 1_000 + id % 10)), cache.generation()));
        }
    }

    @Test
    void theBoundIsAPropertyOfTheUnit() throws Exception {
        try (EntityManagerFactory emf = factory("2"); EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            for (long id = 1; id <= 5; id++) {
                em.persist(new CacheEntry(id, "entry " + id));
            }
            em.getTransaction().commit();
            SecondLevelCache cache = emf.getCache().unwrap(SecondLevelCache.class);
            assertThat(held(cache, CacheEntry.class, 1, 5)).isEqualTo(2);
        }
    }

    @Test
    void aBoundThatIsNoPositiveIntegerRefusesTheFactory() {
        assertThatThrownBy(() -> factory("0")).isInstanceOf(PersistenceException.class)
            .hasMessageContaining(EntityManagerFactoryImpl.CACHE_MAX_ENTITIES).hasMessageContaining("'0'");
        assertThatThrownBy(() -> factory("many")).isInstanceOf(PersistenceException.class)
            .hasMessageContaining(EntityManagerFactoryImpl.CACHE_MAX_ENTITIES).hasMessageContaining("'many'");
    }

    private static EntityManagerFactory factory(String bound) throws Exception {
        String url = "jdbc:h2:mem:l2-bound-" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
        try (Connection connection = DriverManager.getConnection(url, "sa", ""); Statement ddl = connection.createStatement()) {
            ddl.execute("create table CacheEntry (id bigint primary key, name varchar(100))");
        }
        return new PersistenceConfiguration("l2-bound-" + DATABASES.get())
            .provider("io.vidocq.jakartaee.noether.jpa.core.NoetherPersistenceProvider")
            .managedClass(CacheEntry.class)
            .property(PersistenceConfiguration.JDBC_URL, url)
            .property(PersistenceConfiguration.JDBC_USER, "sa")
            .property(EntityManagerFactoryImpl.CACHE_MAX_ENTITIES, bound)
            .sharedCacheMode(SharedCacheMode.ENABLE_SELECTIVE)
            .createEntityManagerFactory();
    }
}
