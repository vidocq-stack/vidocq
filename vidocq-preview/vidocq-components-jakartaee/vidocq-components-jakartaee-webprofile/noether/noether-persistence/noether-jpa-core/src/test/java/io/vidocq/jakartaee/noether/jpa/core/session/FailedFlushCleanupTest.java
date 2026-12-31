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
import static org.assertj.core.api.Assertions.catchThrowable;

import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.RollbackException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * §7.5.3–7.5.4: the cleanup of a resource-local transaction whose flush before the commit fails. It ends the transaction
 * whatever else fails meanwhile, and keeps every such failure on the one the commit throws.
 */
class FailedFlushCleanupTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();

    /** Thrown by the flush of a test, as an entity callback may. */
    static final class FlushError extends Error {
        FlushError() {
            super("the flush failed");
        }
    }

    /** A listener whose flush and rollback notice each test decides. */
    static final class FakeListener implements TransactionListener {
        Consumer<Connection> flush = _ -> { };
        Runnable onRollback = () -> { };
        final AtomicInteger rollbacks = new AtomicInteger();
        final AtomicInteger commits = new AtomicInteger();

        @Override
        public void beforeCommit(Connection connection) {
            flush.accept(connection);
        }

        @Override
        public void afterRollback() {
            rollbacks.incrementAndGet();
            onRollback.run();
        }

        @Override
        public void afterCommit() {
            commits.incrementAndGet();
        }
    }

    /** Connections whose rollback, or whose release, fails when a test says so. */
    static final class FailingDataSource extends CountingDataSource {
        volatile boolean failRollback;
        volatile boolean failClose;

        FailingDataSource(String url) {
            super(url);
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection delegate = super.getConnection();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (_, method, arguments) -> {
                    if (failRollback && method.getName().equals("rollback") && arguments == null) {
                        throw new SQLException("rollback refused");
                    }
                    Object result;
                    try {
                        result = method.invoke(delegate, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (failClose && method.getName().equals("close")) {
                        throw new SQLException("close refused");
                    }
                    return result;
                });
        }
    }

    private FailingDataSource dataSource;
    private EntityManagerFactory emf;
    private EntityManagerFactoryImpl factory;
    private FakeListener listener;
    private ResourceLocalTransaction transaction;

    @BeforeEach
    void open() {
        dataSource = new FailingDataSource("jdbc:h2:mem:cleanup-" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1");
        emf = Persistence.createEntityManagerFactory("h2", Map.of("jakarta.persistence.nonJtaDataSource", dataSource));
        factory = emf.unwrap(EntityManagerFactoryImpl.class);
        listener = new FakeListener();
        transaction = new ResourceLocalTransaction(factory, listener);
    }

    @AfterEach
    void close() {
        dataSource.failRollback = false;
        dataSource.failClose = false;
        if (emf.isOpen()) {
            emf.close();
        }
    }

    private void assertEnded() {
        assertThat(transaction.isActive()).isFalse();
        assertThat(factory.activeTransactionCount()).isZero();
    }

    @Test
    void aCompletedFlushIsCommittedWithoutCleanup() {
        transaction.begin();
        transaction.commit();
        assertEnded();
        assertThat(listener.commits).hasValue(1);
        assertThat(listener.rollbacks).hasValue(0);
        assertThat(dataSource.open).hasValue(0);
    }

    @Test
    void aFailedRollbackIsKeptOnTheFailureOfTheFlush() {
        IllegalStateException refused = new IllegalStateException("refused by the flush");
        listener.flush = _ -> { throw refused; };
        dataSource.failRollback = true;
        transaction.begin();
        Throwable thrown = catchThrowable(transaction::commit);
        assertThat(thrown).isInstanceOf(RollbackException.class).hasCause(refused);
        assertThat(refused.getSuppressed()).singleElement().isInstanceOf(PersistenceException.class)
            .extracting(Throwable::getMessage).asString().startsWith("The rollback failed");
        assertEnded();
        assertThat(listener.rollbacks).hasValue(1);
        assertThat(dataSource.open).hasValue(0);
    }

    @Test
    void aFailingListenerIsKeptOnAnErrorOfTheFlush() {
        FlushError error = new FlushError();
        IllegalStateException listenerFailure = new IllegalStateException("the listener failed");
        listener.flush = _ -> { throw error; };
        listener.onRollback = () -> { throw listenerFailure; };
        transaction.begin();
        Throwable thrown = catchThrowable(transaction::commit);
        assertThat(thrown).isSameAs(error);
        assertThat(error.getSuppressed()).containsExactly(listenerFailure);
        assertEnded();
        assertThat(dataSource.open).hasValue(0);
    }

    @Test
    void aConnectionThatCannotBeReleasedIsKeptOnAnErrorOfTheFlush() {
        FlushError error = new FlushError();
        listener.flush = _ -> { throw error; };
        dataSource.failClose = true;
        transaction.begin();
        Throwable thrown = catchThrowable(transaction::commit);
        assertThat(thrown).isSameAs(error);
        assertThat(error.getSuppressed()).singleElement().isInstanceOf(PersistenceException.class)
            .extracting(Throwable::getMessage).asString().startsWith("Unable to release the connection");
        assertEnded();
    }

    @Test
    void everyFailureOfTheCleanupIsKept() {
        IllegalStateException refused = new IllegalStateException("refused by the flush");
        IllegalStateException listenerFailure = new IllegalStateException("the listener failed");
        listener.flush = _ -> { throw refused; };
        listener.onRollback = () -> { throw listenerFailure; };
        dataSource.failRollback = true;
        dataSource.failClose = true;
        transaction.begin();
        Throwable thrown = catchThrowable(transaction::commit);
        assertThat(thrown).isInstanceOf(RollbackException.class).hasCause(refused);
        assertThat(refused.getSuppressed()).singleElement().isInstanceOf(PersistenceException.class);
        Throwable rollbackFailure = refused.getSuppressed()[0];
        assertThat(rollbackFailure.getSuppressed()).hasSize(2);
        assertThat(rollbackFailure.getSuppressed()[0]).isSameAs(listenerFailure);
        assertThat(rollbackFailure.getSuppressed()[1]).hasMessageStartingWith("Unable to release the connection");
        assertEnded();
    }

    @Test
    void aFlushThatEndedTheTransactionItselfLeavesNothingToCleanUp() {
        IllegalStateException refused = new IllegalStateException("refused after a rollback");
        listener.flush = _ -> {
            transaction.rollback();
            throw refused;
        };
        transaction.begin();
        Throwable thrown = catchThrowable(transaction::commit);
        assertThat(thrown).isInstanceOf(RollbackException.class).hasCause(refused);
        assertThat(refused.getSuppressed()).isEmpty();
        assertThat(listener.rollbacks).hasValue(1);
        assertEnded();
        assertThat(dataSource.open).hasValue(0);
    }
}
