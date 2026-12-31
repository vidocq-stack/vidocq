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

import io.vidocq.jakartaee.noether.jpa.core.jdbc.ConnectionSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The connection the table generators of a factory allocate on, one allocation at a time (BUG-20261214-12). The
 * factory {@linkplain #reserve() takes it when it starts}, while the transactions hold none of the pool, and keeps it
 * until it closes: an allocation never waits for a connection the transactions hold, none of which comes back before
 * its transaction has its identifier.
 *
 * <p>Each allocation runs in a transaction of its own on that connection, which it commits, or rolls back whatever
 * stops it. An allocation that fails on a connection that is no longer valid is run once more on a new connection. A
 * new connection, the first one included when the factory could not take it at start, is acquired outside the lock
 * that the allocations of every generator share: a slow pool keeps only the caller waiting.
 */
public final class AllocationConnection {

    private static final System.Logger LOG = System.getLogger(AllocationConnection.class.getName());
    private static final int VALIDATION_SECONDS = 2;

    /** One allocation: the block it moves a generator row forward by, on {@code own}. */
    @FunctionalInterface
    interface Allocation {
        long[] on(Connection own) throws SQLException;
    }

    private final ConnectionSource source;
    private final ReentrantLock lock = new ReentrantLock();
    private Connection connection; // guarded by lock
    private boolean closed; // guarded by lock

    public AllocationConnection(ConnectionSource source) {
        this.source = source;
    }

    /**
     * Takes the connection now, when the factory starts. A failure, an SQLException or whatever else the data source
     * throws, is logged and left to the first allocation, which then acquires the connection itself: a factory that
     * started without a connection before still starts.
     */
    public void reserve() {
        try {
            install(fresh());
        } catch (SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "The connection the TABLE identifier generators allocate on could not be "
                + "taken when the factory started; the first allocation takes it: " + e.getMessage(), e);
        }
    }

    /** Runs {@code allocation} on the connection, in a transaction of its own that it commits. */
    long[] allocate(Allocation allocation) throws SQLException {
        SQLException first;
        lock.lock();
        try {
            Connection kept = open();
            if (kept != null) {
                try {
                    return run(kept, allocation);
                } catch (SQLException e) {
                    if (kept.isValid(VALIDATION_SECONDS)) {
                        throw e; // the allocation itself failed: a missing table, a refused statement
                    }
                    drop(e);
                    first = e;
                }
            } else {
                first = null;
            }
        } finally {
            lock.unlock();
        }
        return allocateOnNewConnection(allocation, first);
    }

    /** Acquires a new connection outside the lock, then runs {@code allocation} on it, once. */
    private long[] allocateOnNewConnection(Allocation allocation, SQLException first) throws SQLException {
        Connection fresh;
        try {
            fresh = fresh();
        } catch (SQLException e) {
            if (first != null) {
                e.addSuppressed(first);
            }
            throw e;
        }
        install(fresh);
        lock.lock();
        try {
            Connection kept = open();
            if (kept == null) {
                throw new SQLException("The connection to allocate identifiers on was closed");
            }
            try {
                return run(kept, allocation);
            } catch (SQLException e) {
                drop(e);
                if (first != null) {
                    e.addSuppressed(first);
                }
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /** The kept connection, {@code null} when there is none. Called under the lock. */
    private Connection open() throws SQLException {
        if (closed) {
            throw new SQLException("The identifier generators of the factory are closed");
        }
        return connection;
    }

    /** Runs {@code allocation} on {@code own} and commits it; rolls it back whatever else stops it, an error included. */
    private long[] run(Connection own, Allocation allocation) throws SQLException {
        try (Pending pending = new Pending(own)) {
            long[] block = allocation.on(own);
            own.commit();
            pending.committed();
            return block;
        }
    }

    /** The transaction of one allocation on the kept connection: closing it rolls it back unless it was committed. */
    private final class Pending implements AutoCloseable {
        private final Connection own;
        private boolean done;

        Pending(Connection own) {
            this.own = own;
        }

        void committed() {
            done = true;
        }

        @Override
        public void close() {
            if (done) {
                return;
            }
            try {
                own.rollback();
            } catch (SQLException e) {
                LOG.log(System.Logger.Level.DEBUG, "An allocation could not be rolled back: its connection is replaced", e);
                drop(null); // own is the kept connection: run is only called with it, under the lock
            }
        }
    }

    private Connection fresh() throws SQLException {
        Connection fresh = source.acquire();
        try {
            fresh.setAutoCommit(false);
        } catch (SQLException e) {
            closeQuietly(fresh, e);
            throw e;
        }
        return fresh;
    }

    /** Keeps {@code fresh}, unless another connection is kept already or the factory closed meanwhile. */
    private void install(Connection fresh) {
        boolean kept;
        lock.lock();
        try {
            kept = connection == null && !closed;
            if (kept) {
                connection = fresh;
            }
        } finally {
            lock.unlock();
        }
        if (!kept) {
            closeQuietly(fresh, null);
        }
    }

    /** Closes the kept connection. Called under the lock. */
    private void drop(Exception failure) {
        Connection dropped = connection;
        connection = null;
        if (dropped != null) {
            closeQuietly(dropped, failure);
        }
    }

    private static void closeQuietly(Connection connection, Exception failure) {
        try {
            connection.close();
        } catch (SQLException e) {
            if (failure != null) {
                failure.addSuppressed(e);
            }
        }
    }

    /** Gives the connection back; an allocation fails afterwards. */
    public void close() {
        lock.lock();
        try {
            closed = true;
            drop(null);
        } finally {
            lock.unlock();
        }
    }
}
