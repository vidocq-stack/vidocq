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
package io.vidocq.jakartaee.noether.jpa.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.vidocq.jakartaee.noether.jpa.core.model.build.fixtures.Crew;
import io.vidocq.jakartaee.noether.jpa.core.model.build.fixtures.Sailor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceConfiguration;
import jakarta.persistence.Query;
import jakarta.persistence.QueryTimeoutException;
import jakarta.persistence.StoredProcedureQuery;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261204-61: a query that exceeds its timeout throws a {@link QueryTimeoutException}, and the transaction goes on
 * (§3.11.1, §3.12): H2 rolls back the statement alone. Each statement joins a thousand rows four times: it never ends.
 */
class ExpiredQueryTimeoutTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final String ENDLESS_COUNT = "select count(a) from Crew a, Crew b, Crew c, Crew d "
        + "where a.id + b.id + c.id + d.id = -1";

    private EntityManagerFactory factory;
    private EntityManager em;

    @BeforeEach
    void open() {
        factory = new PersistenceConfiguration("expired-timeouts")
            .provider("io.vidocq.jakartaee.noether.jpa.core.NoetherPersistenceProvider")
            .managedClass(Crew.class).managedClass(Sailor.class)
            .property(PersistenceConfiguration.JDBC_URL,
                "jdbc:h2:mem:expired-timeouts-" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1")
            .property(PersistenceConfiguration.JDBC_USER, "sa")
            .property("jakarta.persistence.schema-generation.database.action", "drop-and-create")
            .createEntityManagerFactory();
        em = factory.createEntityManager();
        em.getTransaction().begin();
        em.createNativeQuery("insert into Crew (id, name, version) select x, 'crew', 0 from system_range(1, 1000)")
            .executeUpdate();
        em.getTransaction().commit();
    }

    @AfterEach
    void close() {
        em.close();
        factory.close();
    }

    @Test
    void aJpqlQueryOutsideATransaction() {
        Query endless = em.createQuery(ENDLESS_COUNT).setTimeout(1);

        assertThatThrownBy(endless::getSingleResult).isInstanceOf(QueryTimeoutException.class)
            .hasMessageContaining(ENDLESS_COUNT);
    }

    @Test
    void aJpqlQueryLeavesTheTransactionGoingOn() {
        Query endless = em.createQuery(ENDLESS_COUNT).setTimeout(1);

        theTransactionGoesOnAfter(endless::getSingleResult);
    }

    @Test
    void aJpqlQueryThatLocksItsRows() {
        Query endless = em.createQuery("select a from Crew a where (" + ENDLESS_COUNT.replace("(a)", "(b)")
            .replace("Crew a, ", "Crew e, ").replace("a.id", "e.id") + ") = 1")
            .setLockMode(LockModeType.PESSIMISTIC_WRITE).setTimeout(1);

        theTransactionGoesOnAfter(endless::getResultList);
    }

    @Test
    void aNativeQuery() {
        Query endless = em.createNativeQuery(ENDLESS_COUNT.replace("(a)", "(*)")).setTimeout(1);

        theTransactionGoesOnAfter(endless::getSingleResult);
    }

    @Test
    void aBulkUpdate() {
        Query endless = em.createQuery("update Crew u set u.name = 'late' where (" + ENDLESS_COUNT + ") = 0").setTimeout(1);

        theTransactionGoesOnAfter(endless::executeUpdate);
    }

    @Test
    void aNativeUpdate() {
        Query endless = em.createNativeQuery("update Crew set name = 'late' where ("
            + ENDLESS_COUNT.replace("(a)", "(*)") + ") = 0").setTimeout(1);

        theTransactionGoesOnAfter(endless::executeUpdate);
    }

    @Test
    void aStoredProcedure() {
        em.getTransaction().begin();
        em.createNativeQuery("""
            create alias ENDLESS as $$
            int endless(Connection connection) throws SQLException {
                try (ResultSet rows = connection.createStatement().executeQuery("%s")) {
                    rows.next();
                    return rows.getInt(1);
                }
            }
            $$""".formatted(ENDLESS_COUNT.replace("(a)", "(*)"))).executeUpdate();
        em.getTransaction().commit();
        StoredProcedureQuery endless = em.createStoredProcedureQuery("ENDLESS").setTimeout(1);

        theTransactionGoesOnAfter(endless::execute);
    }

    /** Runs {@code query}, whose timeout expires, between two changes of one transaction, which commits both. */
    private void theTransactionGoesOnAfter(Runnable query) {
        em.getTransaction().begin();
        em.persist(new Crew(2001, "before"));

        assertThatThrownBy(query::run).isInstanceOf(QueryTimeoutException.class);

        assertThat(em.getTransaction().getRollbackOnly()).isFalse();
        em.persist(new Crew(2002, "after"));
        em.getTransaction().commit();
        assertThat(em.createQuery("select c.name from Crew c where c.id > 2000 order by c.id", String.class).getResultList())
            .containsExactly("before", "after");
        assertThat(em.createQuery("select count(c) from Crew c where c.name = 'late'", Long.class).getSingleResult()).isZero();
    }
}
