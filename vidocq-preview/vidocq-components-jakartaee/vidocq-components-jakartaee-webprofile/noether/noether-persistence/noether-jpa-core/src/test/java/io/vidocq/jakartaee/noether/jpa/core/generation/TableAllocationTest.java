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
package io.vidocq.jakartaee.noether.jpa.core.generation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.vidocq.jakartaee.noether.jpa.core.flush.Dialects;
import io.vidocq.jakartaee.noether.jpa.core.jdbc.ConnectionSource;
import io.vidocq.jakartaee.noether.jpa.core.mapping.MappedEntity;
import io.vidocq.jakartaee.noether.jpa.core.mapping.MappedUnit;
import io.vidocq.jakartaee.noether.jpa.core.model.build.fixtures.Stamp;
import io.vidocq.jakartaee.noether.jpa.dialect.Dialect;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.TableGenerator;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261214-12: the block of a TABLE generator is allocated on a connection of its own while the persisting
 * transaction keeps its connection. Transactions that hold every connection the pool lets them have, and need a new
 * block at once, must not all wait for one more connection: the allocations are made one at a time, on a connection
 * taken when the generators start and kept for them.
 */
class TableAllocationTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final Dialect H2 = Dialects.resolve("H2", 2, 0, null, TableAllocationTest.class.getClassLoader());
    private static final String COUNT = "select SEQ_COUNT from SEQUENCE where SEQ_NAME = ?";
    private static final String CREATE_TABLE = "create table SEQUENCE (SEQ_NAME varchar(20) primary key, SEQ_COUNT bigint)";

    private String url;
    private Connection database;
    private MappedUnit mapping;

    @BeforeEach
    void open() throws SQLException {
        url = "jdbc:h2:mem:table-allocation-" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=500";
        database = DriverManager.getConnection(url, "sa", "");
        try (Statement ddl = database.createStatement()) {
            ddl.execute(CREATE_TABLE);
        }
        mapping = MappedUnit.of(List.of(Ticket.class.getName(), Stamp.class.getName()),
            TableAllocationTest.class.getClassLoader());
    }

    @AfterEach
    void close() throws SQLException {
        database.close();
    }

    private MappedEntity ticket() {
        return mapping.entity(Ticket.class).orElseThrow();
    }

    private long count(String row) throws SQLException {
        try (PreparedStatement query = database.prepareStatement(COUNT)) {
            query.setString(1, row);
            try (ResultSet value = query.executeQuery()) {
                value.next();
                return value.getLong(1);
            }
        }
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = database.createStatement()) {
            statement.execute(sql);
        }
    }

    @Test
    void transactionsHoldingWhatThePoolLeavesThemStillGetANewBlock() throws Exception {
        int size = 3;
        BoundedSource pool = new BoundedSource(url, size, Duration.ofSeconds(1));
        IdGenerators ids = new IdGenerators(H2, pool);
        MappedEntity ticket = ticket();
        List<Connection> transactions = pool.drain(); // every connection the pool still hands out
        Set<Object> generated = ConcurrentHashMap.newKeySet();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (Connection transaction : transactions) {
                futures.add(threads.submit(() -> generated.add(ids.next(ticket, transaction))));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            for (Connection transaction : transactions) {
                transaction.close();
            }
            ids.close();
        }
        assertThat(generated).hasSameSizeAs(transactions);
        assertThat(transactions).as("the generators keep one connection of the pool").hasSize(size - 1);
    }

    @Test
    void concurrentCallersWaitForOneNewBlockInsteadOfEachFetchingOne() throws Exception {
        IdGenerators ids = new IdGenerators(H2, new BoundedSource(url, 32, Duration.ofSeconds(5)));
        MappedEntity stamp = mapping.entity(Stamp.class).orElseThrow();
        int callers = 16;
        CountDownLatch start = new CountDownLatch(1);
        Set<Object> generated = ConcurrentHashMap.newKeySet();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < callers; t++) {
                futures.add(threads.submit(() -> {
                    start.await();
                    generated.add(ids.next(stamp, null));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            ids.close();
        }
        assertThat(generated).hasSize(callers);
        assertThat(count("SEQ_GEN")).as("one block of 50 serves the 16 callers").isEqualTo(50);
    }

    @Test
    void aBrokenKeptConnectionIsReplacedAndTheAllocationRunOnceMore() throws SQLException {
        BoundedSource pool = new BoundedSource(url, 4, Duration.ofSeconds(1));
        IdGenerators ids = new IdGenerators(H2, pool);
        pool.lent().getFirst().close(); // the database dropped it

        assertThat(ids.next(ticket(), null)).isNotNull();

        assertThat(pool.acquired()).isEqualTo(2);
        ids.close();
        assertThat(pool.lent()).allSatisfy(connection -> assertThat(connection.isClosed()).isTrue());
    }

    @Test
    void anAllocationThatFailsOnAValidConnectionKeepsIt() throws SQLException {
        BoundedSource pool = new BoundedSource(url, 4, Duration.ofSeconds(1));
        IdGenerators ids = new IdGenerators(H2, pool);
        MappedEntity ticket = ticket();
        execute("drop table SEQUENCE");

        assertThatThrownBy(() -> ids.next(ticket, null)).isInstanceOf(PersistenceException.class)
            .hasMessageContaining("the generator table SEQUENCE");

        execute(CREATE_TABLE);
        assertThat(ids.next(ticket, null)).isNotNull();
        assertThat(pool.acquired()).as("the same connection").isEqualTo(1);
        ids.close();
    }

    @Test
    void aReplacementThatCannotBeAcquiredFailsTheAllocationWithBothCauses() throws SQLException {
        AtomicInteger calls = new AtomicInteger();
        BoundedSource pool = new BoundedSource(url, 4, Duration.ofSeconds(1));
        ConnectionSource once = () -> {
            if (calls.incrementAndGet() > 1) {
                throw new SQLException("the database is down");
            }
            return pool.acquire();
        };
        IdGenerators ids = new IdGenerators(H2, once);
        MappedEntity ticket = ticket();
        pool.lent().getFirst().close();

        assertThatThrownBy(() -> ids.next(ticket, null)).isInstanceOf(PersistenceException.class)
            .hasMessageContaining("the database is down")
            .cause().satisfies(cause -> assertThat(cause.getSuppressed()).hasSize(1));
        ids.close();
    }

    @Test
    void aConnectionThatCouldNotBeTakenAtStartIsTakenByTheFirstAllocation() {
        AtomicInteger calls = new AtomicInteger();
        BoundedSource pool = new BoundedSource(url, 4, Duration.ofSeconds(1));
        ConnectionSource lateDatabase = () -> {
            if (calls.incrementAndGet() == 1) {
                throw new SQLException("the database is not up yet");
            }
            return pool.acquire();
        };
        IdGenerators ids = new IdGenerators(H2, lateDatabase);

        assertThat(ids.next(ticket(), null)).isNotNull();
        assertThat(calls).hasValue(2);
        ids.close();
    }

    /** A data source that refuses at start in its own way, not with an SQLException, does not stop the factory. */
    @Test
    void aDataSourceThatFailsAtStartWithARuntimeExceptionLeavesTheConnectionToTheFirstAllocation() {
        AtomicInteger calls = new AtomicInteger();
        BoundedSource pool = new BoundedSource(url, 4, Duration.ofSeconds(1));
        ConnectionSource standIn = () -> {
            if (calls.incrementAndGet() == 1) {
                throw new UnsupportedOperationException("not a pool yet");
            }
            return pool.acquire();
        };
        IdGenerators ids = new IdGenerators(H2, standIn);

        assertThat(ids.next(ticket(), null)).isNotNull();
        assertThat(calls).hasValue(2);
        ids.close();
    }

    @Test
    void closedGeneratorsRefuseToAllocateAndGiveTheirConnectionBack() {
        BoundedSource pool = new BoundedSource(url, 4, Duration.ofSeconds(1));
        IdGenerators ids = new IdGenerators(H2, pool);
        MappedEntity ticket = ticket();
        ids.close();

        assertThatThrownBy(() -> ids.next(ticket, null)).isInstanceOf(PersistenceException.class)
            .hasMessageContaining("closed");
        assertThat(pool.lent()).allSatisfy(connection -> assertThat(connection.isClosed()).isTrue());
    }

    @Test
    void aReplacementAcquiredWhileTheFactoryClosesIsGivenBack() throws Exception {
        BoundedSource pool = new BoundedSource(url, 4, Duration.ofSeconds(1));
        CountDownLatch acquiring = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ConnectionSource slow = () -> {
            if (calls.incrementAndGet() > 1) {
                acquiring.countDown();
                await(closed);
            }
            return pool.acquire();
        };
        IdGenerators ids = new IdGenerators(H2, slow);
        MappedEntity ticket = ticket();
        pool.lent().getFirst().close();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Object> allocation = threads.submit(() -> ids.next(ticket, null));
            assertThat(acquiring.await(10, TimeUnit.SECONDS)).isTrue();
            ids.close();
            closed.countDown();
            assertThatThrownBy(() -> allocation.get(10, TimeUnit.SECONDS)).hasRootCauseMessage(
                "The identifier generators of the factory are closed");
        }
        assertThat(pool.lent()).hasSize(2).allSatisfy(connection -> assertThat(connection.isClosed()).isTrue());
    }

    @Test
    void anErrorDuringAnAllocationRollsItBackAndLeavesTheRowUnlocked() throws SQLException {
        execute("insert into SEQUENCE values ('rows', 0)");
        AllocationConnection allocations = new AllocationConnection(new BoundedSource(url, 4, Duration.ofSeconds(1)));
        allocations.reserve();
        AllocationConnection.Allocation failing = own -> {
            try (Statement move = own.createStatement()) {
                move.executeUpdate("update SEQUENCE set SEQ_COUNT = SEQ_COUNT + 100 where SEQ_NAME = 'rows'");
            }
            throw new AssertionError("stopped in the middle of the allocation");
        };

        assertThatThrownBy(() -> allocations.allocate(failing)).isInstanceOf(AssertionError.class);

        execute("update SEQUENCE set SEQ_COUNT = SEQ_COUNT + 1 where SEQ_NAME = 'rows'"); // waits 500 ms if locked
        assertThat(count("rows")).isEqualTo(1);
        allocations.close();
    }

    private static void await(CountDownLatch latch) throws SQLException {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException(e);
        }
    }

    /** A TABLE generator that allocates one identifier at a time: each identifier takes a new block. */
    @Entity(name = "Ticket")
    public static class Ticket {
        @Id
        @GeneratedValue(strategy = GenerationType.TABLE, generator = "tickets")
        @TableGenerator(name = "tickets", allocationSize = 1)
        Long id;
    }

    /**
     * A pool of {@code size} H2 connections: an acquisition waits until one of them is closed, and fails after
     * {@code timeout}, as the pool of a unit does.
     */
    private static final class BoundedSource implements ConnectionSource {
        private final String url;
        private final int size;
        private final Duration timeout;
        private final List<Connection> open = new ArrayList<>();
        private final List<Connection> lent = new ArrayList<>();
        private final ReentrantLock lock = new ReentrantLock();

        BoundedSource(String url, int size, Duration timeout) {
            this.url = url;
            this.size = size;
            this.timeout = timeout;
        }

        @Override
        public Connection acquire() throws SQLException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                Connection connection = tryAcquire();
                if (connection != null) {
                    return connection;
                }
                if (System.nanoTime() - deadline > 0) {
                    throw new SQLException("No connection available within " + timeout);
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
        }

        /** Every connection the pool hands out without waiting. */
        List<Connection> drain() throws SQLException {
            List<Connection> drained = new ArrayList<>();
            for (Connection connection = tryAcquire(); connection != null; connection = tryAcquire()) {
                drained.add(connection);
            }
            return drained;
        }

        List<Connection> lent() {
            lock.lock();
            try {
                return List.copyOf(lent);
            } finally {
                lock.unlock();
            }
        }

        int acquired() {
            return lent().size();
        }

        private Connection tryAcquire() throws SQLException {
            lock.lock();
            try {
                open.removeIf(BoundedSource::closed);
                if (open.size() >= size) {
                    return null;
                }
                Connection connection = DriverManager.getConnection(url, "sa", "");
                open.add(connection);
                lent.add(connection);
                return connection;
            } finally {
                lock.unlock();
            }
        }

        private static boolean closed(Connection connection) {
            try {
                return connection.isClosed();
            } catch (SQLException _) {
                return true;
            }
        }
    }
}
