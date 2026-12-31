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
package io.vidocq.jakartaee.mansart.transactions.cdi;

import io.vidocq.jakartaee.vauban.api.TransactionNotifier;
import jakarta.transaction.RollbackException;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;

/**
 * Tells Vauban when the current transaction completes, so that transactional observer methods,
 * {@code @Observes(during = ...)}, are notified in their phase (CDI 4.1 §9.4.5, Vidocq/vidocq#1239).
 *
 * <p>The listener is an ordinary {@link Synchronization}, not an interposed one: it calls bean methods, which the
 * contract of an interposed synchronization forbids. So the observers run before the interposed synchronizations
 * before completion (what a {@code BEFORE_COMPLETION} observer persists is flushed), and after them once the
 * transaction is complete: the connections are given back and the {@code @TransactionScoped} beans destroyed.
 */
final class MansartTransactionNotifier implements TransactionNotifier {

    private final TransactionManager tm;

    MansartTransactionNotifier(TransactionManager tm) {
        this.tm = tm;
    }

    @Override
    public Registration register(Listener listener) {
        try {
            Transaction tx = tm.getTransaction();
            if (tx == null) return Registration.NO_TRANSACTION;
            return switch (tx.getStatus()) {
                case Status.STATUS_ACTIVE -> {
                    tx.registerSynchronization(new Completion(listener));
                    yield Registration.REGISTERED;
                }
                // Complete, and still bound to the thread while its synchronizations are told: an event an
                // observer fires then is in no transaction. UNKNOWN is a settled status too: a commit that failed.
                case Status.STATUS_NO_TRANSACTION, Status.STATUS_COMMITTED, Status.STATUS_ROLLEDBACK,
                     Status.STATUS_UNKNOWN -> Registration.NO_TRANSACTION;
                default -> Registration.REFUSED;
            };
        } catch (RollbackException | SystemException | IllegalStateException _) {
            // The timeout marked the transaction rollback-only, from its own thread, since the status was read
            return Registration.REFUSED;
        }
    }

    private record Completion(Listener listener) implements Synchronization {
        @Override
        public void beforeCompletion() {
            listener.beforeCompletion();
        }

        @Override
        public void afterCompletion(int status) {
            listener.afterCompletion(status == Status.STATUS_COMMITTED);
        }
    }
}
