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
package io.vidocq.huygens.transactions;

import jakarta.inject.Singleton;
import jakarta.transaction.HeuristicMixedException;
import jakarta.transaction.HeuristicRollbackException;
import jakarta.transaction.InvalidTransactionException;
import jakarta.transaction.NotSupportedException;
import jakarta.transaction.RollbackException;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;

import javax.transaction.xa.XAResource;

/**
 * A fake {@link TransactionManager} for the provider tests: the association is a
 * thread-local, {@link #resume(Transaction)} refuses when a transaction is already
 * active on the thread — the semantics the provider relies on. Each transaction is
 * a named {@link FakeTransaction}. {@link Singleton}: one instance per container,
 * so the thread-local association is the one the provider looks up.
 */
@Singleton
public final class FakeTransactionManager implements TransactionManager {

    private final ThreadLocal<FakeTransaction> active = new ThreadLocal<>();

    public FakeTransactionManager() {
        // No state to initialize: the association thread-local starts empty.
    }

    @Override
    public void begin() throws NotSupportedException, SystemException {
        if (active.get() != null) {
            throw new NotSupportedException("a transaction is already active on this thread");
        }
        active.set(new FakeTransaction("tx-" + System.nanoTime()));
    }

    @Override
    public void commit() throws RollbackException, HeuristicMixedException,
            HeuristicRollbackException, SecurityException, IllegalStateException, SystemException {
        active.remove();
    }

    @Override
    public int getStatus() throws SystemException {
        return active.get() == null ? jakarta.transaction.Status.STATUS_NO_TRANSACTION
                : jakarta.transaction.Status.STATUS_ACTIVE;
    }

    @Override
    public Transaction getTransaction() throws SystemException {
        return active.get();
    }

    @Override
    public void resume(Transaction transaction) throws InvalidTransactionException, IllegalStateException,
            SystemException {
        if (transaction == null) {
            return;
        }
        if (active.get() != null) {
            throw new IllegalStateException("a transaction is already active on this thread");
        }
        if (!(transaction instanceof FakeTransaction fake)) {
            throw new InvalidTransactionException("foreign transaction: " + transaction);
        }
        active.set(fake);
    }

    @Override
    public void rollback() throws IllegalStateException, SecurityException, SystemException {
        active.remove();
    }

    @Override
    public void setRollbackOnly() throws IllegalStateException, SystemException {
        // No-op: the fake never rolls back, the provider tests never read the mark.
    }

    @Override
    public Transaction suspend() throws SystemException {
        FakeTransaction previous = active.get();
        active.remove();
        return previous;
    }

    @Override
    public void setTransactionTimeout(int seconds) throws SystemException {
        // No-op: the fake has no timeout to configure.
    }

    /** A named fake transaction. */
    static final class FakeTransaction implements Transaction {
        private final String name;

        FakeTransaction(String name) {
            this.name = name;
        }

        @Override
        public void commit() throws RollbackException, HeuristicMixedException,
                HeuristicRollbackException, SecurityException, IllegalStateException, SystemException {
            // No-op: the fake transaction has no resource to commit.
        }

        @Override
        public boolean delistResource(XAResource resource, int flag) throws IllegalStateException, SystemException {
            // No resource is ever enlisted, so there is nothing to delist.
            return false;
        }

        @Override
        public boolean enlistResource(XAResource resource) throws RollbackException, IllegalStateException,
                SystemException {
            // No-op: the provider tests never enlist a resource.
            return false;
        }

        @Override
        public int getStatus() throws SystemException {
            return jakarta.transaction.Status.STATUS_ACTIVE;
        }

        @Override
        public void registerSynchronization(jakarta.transaction.Synchronization synchronization)
                throws RollbackException, IllegalStateException, SystemException {
            // No-op: the provider tests register no synchronization.
        }

        @Override
        public void rollback() throws IllegalStateException, SystemException {
            // No-op: the fake transaction has no resource to roll back.
        }

        @Override
        public void setRollbackOnly() throws IllegalStateException, SystemException {
            // No-op: the fake never rolls back, the provider tests never read the mark.
        }

        @Override
        public String toString() {
            return name;
        }
    }
}
