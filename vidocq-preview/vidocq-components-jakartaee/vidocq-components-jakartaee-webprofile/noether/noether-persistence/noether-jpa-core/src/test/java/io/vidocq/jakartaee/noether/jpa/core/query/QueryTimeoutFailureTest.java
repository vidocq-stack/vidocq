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

import io.vidocq.jakartaee.noether.jpa.dialect.StandardDialect;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.QueryTimeoutException;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/** BUG-20261204-61: which exception an expired query timeout is, by what the database did to the transaction (§3.11.1). */
class QueryTimeoutFailureTest {

    private final SQLException canceled = new SQLException("canceling statement due to user request", "57014");

    /** A database where a failed statement leaves the transaction unusable, as PostgreSQL. */
    private static final class AbortingDialect extends StandardDialect {
        @Override
        public String name() {
            return "aborting";
        }

        @Override
        public boolean failureAbortsTransaction() {
            return true;
        }
    }

    private static final class StatementDialect extends StandardDialect {
        @Override
        public String name() {
            return "statement";
        }
    }

    private static PersistenceException failure(SQLException failure, Integer timeout, StandardDialect dialect,
            boolean inTransaction) {
        return QueryTimeouts.failure("The query failed", failure, timeout, () -> dialect, inTransaction);
    }

    @Test
    void theStatementAloneIsRolledBack() {
        assertThat(failure(canceled, 1000, new StatementDialect(), true)).isInstanceOf(QueryTimeoutException.class)
            .hasMessage("The query failed").hasCause(canceled);
        assertThat(failure(canceled, 1000, new AbortingDialect(), false)).as("no transaction to lose")
            .isInstanceOf(QueryTimeoutException.class);
    }

    @Test
    void theDatabaseAbortsTheTransactionWithTheStatement() {
        assertThat(failure(canceled, 1000, new AbortingDialect(), true)).isExactlyInstanceOf(PersistenceException.class)
            .hasMessageContaining("the query timeout expired, and aborting aborts the transaction").hasCause(canceled);
    }

    @Test
    void anotherFailureIsNoTimeout() {
        SQLException syntax = new SQLException("syntax error", "42601");

        assertThat(failure(syntax, 1000, new StatementDialect(), true)).isExactlyInstanceOf(PersistenceException.class);
        assertThat(failure(canceled, null, new StatementDialect(), true)).as("canceled, not by a timeout of the query")
            .isExactlyInstanceOf(PersistenceException.class);
    }
}
