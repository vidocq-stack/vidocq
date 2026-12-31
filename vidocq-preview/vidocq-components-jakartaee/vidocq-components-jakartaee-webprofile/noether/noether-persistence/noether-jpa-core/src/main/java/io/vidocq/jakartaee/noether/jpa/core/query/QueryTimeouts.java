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

import io.vidocq.jakartaee.noether.jpa.dialect.Dialect;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.QueryTimeoutException;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Supplier;

/** The timeout of a query (§3.11.4): set on its JDBC statement, and told from its other failures (§3.11.1, §3.12). */
public final class QueryTimeouts {

    private QueryTimeouts() {
    }

    /** Limits {@code statement} to {@code timeout} milliseconds, rounded up to seconds; {@code null} sets no limit. */
    public static void limit(Statement statement, Integer timeout) throws SQLException {
        if (timeout != null) {
            statement.setQueryTimeout(Math.max(1, (timeout + 999) / 1000));
        }
    }

    /** Whether {@code failure} is the expiry of {@code timeout}; never when the query has none. */
    static boolean expired(Dialect dialect, SQLException failure, Integer timeout) {
        return timeout != null && dialect.isQueryTimeout(failure);
    }

    /**
     * What a query that failed throws: a {@link QueryTimeoutException}, which leaves the transaction as it is, when its
     * {@code timeout} expired and the database rolled back the statement alone; a {@link PersistenceException}, which
     * marks the transaction for rollback, for any other failure, and for a timeout on a database that lost the
     * transaction with the statement (§3.11.1).
     *
     * @param dialects the dialect of the database, asked for only when the query has a timeout: a native query runs on a
     *        database without one
     */
    public static PersistenceException failure(String message, SQLException failure, Integer timeout,
            Supplier<Dialect> dialects, boolean inTransaction) {
        if (timeout == null) {
            return new PersistenceException(message, failure);
        }
        Dialect dialect = dialects.get();
        if (!expired(dialect, failure, timeout)) {
            return new PersistenceException(message, failure);
        }
        if (inTransaction && dialect.failureAbortsTransaction()) {
            return new PersistenceException(message + " (the query timeout expired, and " + dialect.name()
                + " aborts the transaction with the statement)", failure);
        }
        return new QueryTimeoutException(message, failure);
    }
}
