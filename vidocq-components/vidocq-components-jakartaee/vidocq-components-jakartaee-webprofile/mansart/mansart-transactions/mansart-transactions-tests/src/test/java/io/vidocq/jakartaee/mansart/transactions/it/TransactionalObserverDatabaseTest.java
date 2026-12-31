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
package io.vidocq.jakartaee.mansart.transactions.it;

import io.vidocq.jakartaee.mansart.transactions.cdi.MansartTransactionsExtension;
import io.vidocq.jakartaee.mansart.transactions.cdi.MansartTransactionsProducer;
import io.vidocq.jakartaee.mansart.transactions.cdi.TransactionalInterceptor;
import io.vidocq.jakartaee.mansart.transactions.cdi.TransactionalInterceptorRequiresNew;
import io.vidocq.jakartaee.mansart.transactions.jdbc.JtaDataSource;
import io.vidocq.jakartaee.vauban.junit.AddBeans;
import io.vidocq.jakartaee.vauban.junit.VaubanTest;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import jakarta.transaction.NotSupportedException;
import jakarta.transaction.Status;
import jakarta.transaction.SystemException;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.TransactionSynchronizationRegistry;
import jakarta.transaction.Transactional;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Transactional observers over a database (Vidocq/vidocq#1239): what another connection sees in each phase, and the
 * transaction of its own an observer notified after the completion may work in, to write an audit for instance.
 */
@VaubanTest
@AddBeans({
        MansartTransactionsProducer.class,
        MansartTransactionsExtension.class,
        TransactionalInterceptor.class,
        TransactionalInterceptorRequiresNew.class,
        TransactionalObserverDatabaseTest.Orders.class,
        TransactionalObserverDatabaseTest.Audit.class,
        TransactionalObserverDatabaseTest.VisibilityObservers.class,
        TransactionalObserverDatabaseTest.AuditingObservers.class
})
class TransactionalObserverDatabaseTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final List<String> SEEN = new CopyOnWriteArrayList<>();
    private static RecordingDataSource pool;

    @Inject TransactionManager tm;
    @Inject Orders orders;

    /** Observed to look at the database from another connection. */
    public record Watched(int id) { }

    /** Observed to write an audit in a transaction of its own; {@code how} says which way. */
    public record Audited(String how) { }

    private static int committed(String table) {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rows.next();
            return rows.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes through the connection of the current transaction. */
    public abstract static class Writer {
        @Inject TransactionManager manager;
        @Inject TransactionSynchronizationRegistry registry;

        void insert(String table) throws SQLException {
            try (Connection connection = new JtaDataSource(pool, manager, registry).getConnection();
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO " + table + " VALUES (1)");
            }
        }
    }

    @ApplicationScoped
    public static class Orders extends Writer {
        @Inject Event<Object> events;

        @Transactional
        public void place(Object event) throws SQLException {
            insert("orders");
            events.fire(event);
        }

        @Transactional
        public void placeThenFail(Object event) throws SQLException {
            place(event);
            throw new IllegalStateException("expected by the test");
        }
    }

    @ApplicationScoped
    public static class Audit extends Writer {
        @Transactional(Transactional.TxType.REQUIRES_NEW)
        public void inANewTransaction() throws SQLException {
            insert("audit");
        }

        @Transactional
        public void inTheRequiredOne() throws SQLException {
            insert("audit");
        }

        @Transactional(Transactional.TxType.REQUIRES_NEW)
        public void thenFail() throws SQLException {
            insert("audit");
            throw new IllegalStateException("expected by the test");
        }
    }

    @ApplicationScoped
    public static class VisibilityObservers {
        void before(@Observes(during = TransactionPhase.BEFORE_COMPLETION) Watched event) {
            SEEN.add("before " + committed("orders"));
        }

        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) Watched event) throws SQLException {
            SEEN.add("connection given back " + pool.plain.getFirst().isClosed());
            SEEN.add("after " + committed("orders"));
        }
    }

    @ApplicationScoped
    public static class AuditingObservers extends Writer {
        @Inject Audit audit;
        @Inject UserTransaction transaction;

        void success(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(1) Audited event) throws SQLException {
            switch (event.how()) {
                case "requires new" -> audit.inANewTransaction();
                case "required" -> audit.inTheRequiredOne();
                case "failing" -> audit.thenFail();
                case "user transaction" -> {
                    try {
                        transaction.begin();
                        SEEN.add("started");
                    } catch (NotSupportedException | SystemException refused) {
                        SEEN.add(refused.getClass().getSimpleName());
                    }
                }
                default -> { /* the observer below */ }
            }
        }

        @Transactional(Transactional.TxType.REQUIRES_NEW)
        void itself(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(2) Audited event) throws SQLException {
            if ("the observer itself".equals(event.how())) {
                insert("audit");
            }
            SEEN.add("last observer");
        }

        void failure(@Observes(during = TransactionPhase.AFTER_FAILURE) Audited event) throws SQLException {
            audit.inANewTransaction();
        }
    }

    @BeforeEach
    void database() throws SQLException {
        SEEN.clear();
        pool = new RecordingDataSource("tx-observers-" + DATABASES.incrementAndGet(), false);
        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE orders(id INT)");
            statement.execute("CREATE TABLE audit(id INT)");
        }
        pool.plain.clear();
    }

    @AfterEach
    void cleanup() throws Exception {
        if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
    }

    private void assertCompleteWithNoConnectionLeft() throws Exception {
        assertThat(tm.getStatus()).isEqualTo(Status.STATUS_NO_TRANSACTION);
        for (var connection : pool.plain) {
            assertThat(connection.isClosed()).isTrue();
        }
    }

    @Test
    void anotherConnectionSeesTheRowAfterTheCommitOnly() throws Exception {
        orders.place(new Watched(1));

        assertThat(SEEN).containsExactly("before 0", "connection given back true", "after 1");
        assertCompleteWithNoConnectionLeft();
    }

    @Test
    void anObserverWritesInANewTransactionAfterTheCommit() throws Exception {
        orders.place(new Audited("requires new"));

        assertThat(committed("orders")).isEqualTo(1);
        assertThat(committed("audit")).isEqualTo(1);
        assertCompleteWithNoConnectionLeft();
    }

    @Test
    void anObserverWritesInARequiredTransactionAfterTheCommit() throws Exception {
        orders.place(new Audited("required"));

        assertThat(committed("audit")).isEqualTo(1);
        assertCompleteWithNoConnectionLeft();
    }

    @Test
    void anObserverMethodMayBeTransactionalItself() throws Exception {
        orders.place(new Audited("the observer itself"));

        assertThat(committed("audit")).isEqualTo(1);
        assertCompleteWithNoConnectionLeft();
    }

    @Test
    void anObserverWritesInANewTransactionAfterARollback() throws Exception {
        var event = new Audited("requires new");

        assertThatThrownBy(() -> orders.placeThenFail(event)).isInstanceOf(IllegalStateException.class);

        assertThat(committed("orders")).isZero();
        assertThat(committed("audit")).isEqualTo(1);
        assertCompleteWithNoConnectionLeft();
    }

    /** CDI 4.1 §9.5: an observer method may not directly start a transaction. */
    @Test
    void anObserverCannotStartATransactionItself() throws Exception {
        orders.place(new Audited("user transaction"));

        assertThat(SEEN).containsExactly("NotSupportedException", "last observer");
        assertCompleteWithNoConnectionLeft();
    }

    @Test
    void theTransactionOfAnObserverThatFailsRollsBackAlone() throws Exception {
        orders.place(new Audited("failing"));

        assertThat(committed("orders")).isEqualTo(1);
        assertThat(committed("audit")).isZero();
        assertThat(SEEN).containsExactly("last observer");
        assertCompleteWithNoConnectionLeft();
    }
}
