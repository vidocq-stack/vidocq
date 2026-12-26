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

import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.transaction.Transaction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The snapshot mechanics (PLAN.md H6): applying a captured association suspends
 * whatever the execution thread holds, resumes the captured one, and the restorer
 * gives the execution thread exactly its own association back.
 */
class TxSnapshotTest {

    @Test
    void applyingACapturedTransactionSuspendsTheThreadsOwnAndRestoresItAfter() throws Exception {
        FakeTransactionManager manager = new FakeTransactionManager();
        manager.begin();
        Transaction mine = manager.getTransaction();
        manager.suspend();
        manager.begin();
        Transaction captured = manager.getTransaction();
        manager.suspend();
        // The execution thread holds "mine"; the snapshot captured "captured".
        manager.resume(mine);

        TxSnapshot snapshot = new TxSnapshot(manager, captured);
        ThreadContextRestorer restorer = snapshot.begin();
        try {
            assertSame(captured, manager.getTransaction(), "the task runs in the captured transaction");
        } finally {
            restorer.endContext();
        }

        assertSame(mine, manager.getTransaction(), "the execution thread gets its own transaction back");
    }

    @Test
    void aClearedSnapshotRunsTheTaskWithNoTransactionAndRestoresAfter() throws Exception {
        FakeTransactionManager manager = new FakeTransactionManager();
        manager.begin();
        Transaction mine = manager.getTransaction();

        TxSnapshot cleared = new TxSnapshot(manager, null);
        ThreadContextRestorer restorer = cleared.begin();
        try {
            assertNull(manager.getTransaction(), "the task runs with no transaction (the spec's cleared semantic)");
        } finally {
            restorer.endContext();
        }

        assertSame(mine, manager.getTransaction(), "the prior transaction is resumed after the task");
    }

    @Test
    void aCapturedNullOnAThreadWithNothingChangesNothing() throws Exception {
        FakeTransactionManager manager = new FakeTransactionManager();

        TxSnapshot snapshot = new TxSnapshot(manager, null);
        ThreadContextRestorer restorer = snapshot.begin();
        try {
            assertNull(manager.getTransaction());
        } finally {
            restorer.endContext();
        }

        assertNull(manager.getTransaction());
    }

    @Test
    void theProviderTypeIsTheSpecConstant() {
        assertEquals("Transaction", new TransactionThreadContextProvider().getThreadContextType());
        assertEquals(jakarta.enterprise.concurrent.ContextServiceDefinition.TRANSACTION,
                TransactionThreadContextProvider.TYPE);
    }
}
