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

import jakarta.persistence.EntityTransaction;
import org.junit.jupiter.api.Test;

/**
 * {@code EntityManagerFactory.callInTransaction} and {@code runInTransaction}, 3.2: the work is "rolled back on any
 * failure", a failure of the commit included, when the commit leaves the transaction active.
 */
class CommitOrRollBackTest {

    /** Thrown by a commit of a test. */
    static final class CommitError extends Error {
        CommitError() {
            super("the commit failed");
        }
    }

    /** An active transaction whose commit and rollback each test decides. */
    static final class FakeTransaction implements EntityTransaction {
        boolean active = true;
        Throwable commitFailure;
        boolean commitEnds;
        RuntimeException rollbackFailure;
        int rollbacks;

        @Override
        public void begin() {
            active = true;
        }

        @Override
        public void commit() {
            if (commitEnds) {
                active = false;
            }
            if (commitFailure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (commitFailure instanceof Error error) {
                throw error;
            }
            active = false;
        }

        @Override
        public void rollback() {
            rollbacks++;
            if (rollbackFailure != null) {
                throw rollbackFailure;
            }
            active = false;
        }

        @Override
        public void setRollbackOnly() {
            // not used by the guard
        }

        @Override
        public boolean getRollbackOnly() {
            return false;
        }

        @Override
        public boolean isActive() {
            return active;
        }

        @Override
        public void setTimeout(Integer timeout) {
            // not used by the guard
        }

        @Override
        public Integer getTimeout() {
            return null;
        }
    }

    @Test
    void aSuccessfulCommitIsNotRolledBack() {
        FakeTransaction transaction = new FakeTransaction();
        EntityManagerFactoryImpl.commitOrRollBack(transaction);
        assertThat(transaction.rollbacks).isZero();
        assertThat(transaction.active).isFalse();
    }

    @Test
    void aFailedCommitThatLeftTheTransactionActiveIsRolledBack() {
        FakeTransaction transaction = new FakeTransaction();
        IllegalStateException failure = new IllegalStateException("the commit failed");
        transaction.commitFailure = failure;
        Throwable thrown = catchThrowable(() -> EntityManagerFactoryImpl.commitOrRollBack(transaction));
        assertThat(thrown).isSameAs(failure);
        assertThat(failure.getSuppressed()).isEmpty();
        assertThat(transaction.rollbacks).isEqualTo(1);
        assertThat(transaction.active).isFalse();
    }

    @Test
    void aFailedRollbackIsKeptOnTheFailureOfTheCommit() {
        FakeTransaction transaction = new FakeTransaction();
        IllegalStateException failure = new IllegalStateException("the commit failed");
        IllegalStateException rollbackFailure = new IllegalStateException("the rollback failed");
        transaction.commitFailure = failure;
        transaction.rollbackFailure = rollbackFailure;
        Throwable thrown = catchThrowable(() -> EntityManagerFactoryImpl.commitOrRollBack(transaction));
        assertThat(thrown).isSameAs(failure);
        assertThat(failure.getSuppressed()).containsExactly(rollbackFailure);
        assertThat(transaction.rollbacks).isEqualTo(1);
    }

    @Test
    void aFailedCommitThatEndedTheTransactionIsNotRolledBackAgain() {
        FakeTransaction transaction = new FakeTransaction();
        IllegalStateException failure = new IllegalStateException("the commit failed");
        transaction.commitFailure = failure;
        transaction.commitEnds = true;
        Throwable thrown = catchThrowable(() -> EntityManagerFactoryImpl.commitOrRollBack(transaction));
        assertThat(thrown).isSameAs(failure);
        assertThat(transaction.rollbacks).isZero();
    }

    @Test
    void anErrorOfTheCommitGoesOnUnchangedAfterTheRollback() {
        FakeTransaction transaction = new FakeTransaction();
        CommitError error = new CommitError();
        transaction.commitFailure = error;
        Throwable thrown = catchThrowable(() -> EntityManagerFactoryImpl.commitOrRollBack(transaction));
        assertThat(thrown).isSameAs(error);
        assertThat(transaction.rollbacks).isEqualTo(1);
        assertThat(transaction.active).isFalse();
    }
}
