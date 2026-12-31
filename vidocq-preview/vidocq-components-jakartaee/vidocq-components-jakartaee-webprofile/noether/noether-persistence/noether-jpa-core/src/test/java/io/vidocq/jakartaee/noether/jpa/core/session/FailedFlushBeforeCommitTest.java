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

import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.EntityTransaction;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PersistenceConfiguration;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.RollbackException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * §7.5.3–7.5.4 and {@code EntityManagerFactory.runInTransaction}: whatever the flush before a commit throws, the
 * transaction is rolled back and ended, and its connection goes back, so a failing request cannot exhaust a pool.
 */
class FailedFlushBeforeCommitTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final int POOL_SIZE = 3;

    @Entity(name = "FailedFlushTarget")
    public static class Target {
        @Id public long id;
        public Target() {}
        Target(long id) { this.id = id; }
    }

    /** A relationship that cascades nothing: a new target makes the flush fail (§3.2.4). */
    @Entity(name = "FailedFlushOwner")
    public static class Owner {
        @Id public long id;
        @ManyToOne public Target target;
        public Owner() {}
        Owner(long id, Target target) { this.id = id; this.target = target; }
    }

    /** Raised by a {@code PreUpdate} callback, which the flush runs. */
    static final class CallbackError extends Error {
        CallbackError() {
            super("the callback failed");
        }
    }

    @Entity(name = "FailedFlushFragile")
    public static class Fragile {
        @Id public long id;
        public String state;
        public Fragile() {}
        Fragile(long id) { this.id = id; this.state = "new"; }

        @PreUpdate
        void preUpdate() {
            throw new CallbackError();
        }
    }

    /** A data source that hands out {@value #POOL_SIZE} connections at most, as a pool would before it waits. */
    static final class BoundedDataSource extends CountingDataSource {
        BoundedDataSource(String url) {
            super(url);
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (open.get() >= POOL_SIZE) {
                throw new SQLException("No connection left: " + POOL_SIZE + " are in use");
            }
            return super.getConnection();
        }
    }

    private BoundedDataSource dataSource;
    private EntityManagerFactory emf;

    @BeforeEach
    void open() {
        dataSource = new BoundedDataSource("jdbc:h2:mem:failed-flush-" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1");
        emf = new PersistenceConfiguration("failed-flush").provider("io.vidocq.jakartaee.noether.jpa.core.NoetherPersistenceProvider")
            .managedClass(Target.class).managedClass(Owner.class).managedClass(Fragile.class)
            .property("jakarta.persistence.nonJtaDataSource", dataSource)
            .property("jakarta.persistence.schema-generation.database.action", "drop-and-create")
            .createEntityManagerFactory();
    }

    @AfterEach
    void close() {
        if (emf.isOpen()) {
            emf.close();
        }
    }

    private int activeTransactions() {
        return emf.unwrap(EntityManagerFactoryImpl.class).activeTransactionCount();
    }

    @Test
    void aFlushRefusingANewTargetEndsTheTransactionOfRunInTransaction() {
        for (int round = 0; round < POOL_SIZE * 3; round++) {
            long id = round;
            assertThatThrownBy(() -> emf.runInTransaction(em -> em.persist(new Owner(id, new Target(id)))))
                .isInstanceOf(RollbackException.class).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(dataSource.open).hasValue(0);
            assertThat(activeTransactions()).isZero();
        }
    }

    @Test
    void aFlushRefusingANewTargetEndsTheTransactionOfItsCommit() {
        try (EntityManager em = emf.createEntityManager()) {
            EntityTransaction tx = em.getTransaction();
            for (int round = 0; round < POOL_SIZE * 3; round++) {
                tx.begin();
                em.persist(new Owner(round, new Target(round)));
                assertThatThrownBy(tx::commit).isInstanceOf(RollbackException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
                assertThat(tx.isActive()).isFalse();
            }
        }
        assertThat(dataSource.open).hasValue(0);
        assertThat(activeTransactions()).isZero();
    }

    @Test
    void anErrorOfTheFlushEndsTheTransaction() {
        emf.runInTransaction(em -> em.persist(new Fragile(1)));
        for (int round = 0; round < POOL_SIZE * 3; round++) {
            // an Error is not wrapped: the transaction is ended, and the Error goes on as it is
            assertThatThrownBy(() -> emf.runInTransaction(em -> em.find(Fragile.class, 1L).state = "changed"))
                .isExactlyInstanceOf(CallbackError.class);
            assertThat(dataSource.open).hasValue(0);
            assertThat(activeTransactions()).isZero();
        }
        try (EntityManager em = emf.createEntityManager()) {
            assertThat(em.find(Fragile.class, 1L).state).isEqualTo("new");
        }
    }

    @Test
    void anErrorOfTheFlushEndsTheTransactionOfItsCommit() {
        emf.runInTransaction(em -> em.persist(new Fragile(1)));
        try (EntityManager em = emf.createEntityManager()) {
            EntityTransaction tx = em.getTransaction();
            for (int round = 0; round < POOL_SIZE * 3; round++) {
                tx.begin();
                em.find(Fragile.class, 1L).state = "changed";
                assertThatThrownBy(tx::commit).isExactlyInstanceOf(CallbackError.class);
                assertThat(tx.isActive()).isFalse();
            }
        }
        assertThat(dataSource.open).hasValue(0);
        assertThat(activeTransactions()).isZero();
    }
}
