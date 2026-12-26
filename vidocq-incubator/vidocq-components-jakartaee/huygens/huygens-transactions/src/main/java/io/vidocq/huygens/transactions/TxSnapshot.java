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
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import jakarta.transaction.InvalidTransactionException;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;

/**
 * A transaction association captured on one thread, applied on another. On
 * {@link #begin()}: whatever transaction the execution thread holds is suspended,
 * and the captured one — {@code null} for a cleared context, or when the submitter
 * had none — is resumed; the restorer suspends again and resumes the previous
 * association, so the execution thread gets exactly its own context back.
 */
final class TxSnapshot implements ThreadContextSnapshot {

    private final TransactionManager manager;
    private final Transaction captured;

    TxSnapshot(TransactionManager manager, Transaction captured) {
        this.manager = manager;
        this.captured = captured;
    }

    @Override
    public ThreadContextRestorer begin() {
        try {
            Transaction previous = manager.suspend();
            if (captured != null) {
                manager.resume(captured);
            }
            return () -> restore(previous);
        } catch (SystemException | InvalidTransactionException e) {
            throw new IllegalStateException("cannot apply the captured transaction on this thread", e);
        }
    }

    private void restore(Transaction previous) {
        try {
            manager.suspend();
            if (previous != null) {
                manager.resume(previous);
            }
        } catch (SystemException | InvalidTransactionException e) {
            throw new IllegalStateException("cannot restore the transaction association of this thread", e);
        }
    }
}
