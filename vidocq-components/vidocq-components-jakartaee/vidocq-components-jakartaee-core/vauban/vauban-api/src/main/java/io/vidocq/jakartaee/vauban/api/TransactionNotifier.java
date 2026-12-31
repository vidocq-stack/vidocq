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
package io.vidocq.jakartaee.vauban.api;

/**
 * Tells the container when the current transaction completes, so that it notifies the transactional observer methods,
 * {@code @Observes(during = ...)}, in their phase of that transaction (CDI 4.1 §9.4.5).
 *
 * <p>Vauban knows no transaction manager. Whoever provides the transactions implements this interface as a CDI bean,
 * {@code @ApplicationScoped} or {@code @Singleton}; the container looks it up by this type the first time an event
 * reaches a transactional observer. Without such a bean there is never a transaction in progress: transactional
 * observers are notified at the same time as the others.
 *
 * <p>With Jakarta Transactions, register an ordinary {@code jakarta.transaction.Synchronization}, with
 * {@code Transaction.registerSynchronization}. Not an interposed one: its contract forbids calling bean methods, which
 * observers are, and it runs next to the synchronization that flushes a persistence context, so what a
 * {@code BEFORE_COMPLETION} observer persists could miss the flush.
 *
 * {@snippet lang = java:
 * @Singleton
 * public class JtaNotifier implements TransactionNotifier {
 *     @Inject TransactionManager manager;
 *
 *     public Registration register(Listener listener) {
 *         // STATUS_ACTIVE: register a Synchronization that calls the listener, and answer REGISTERED
 *         // STATUS_MARKED_ROLLBACK, or a registration the transaction refuses: answer REFUSED
 *         // no transaction: answer NO_TRANSACTION
 *     }
 * }
 * }
 */
public interface TransactionNotifier {

    /**
     * Registers {@code listener} with the transaction associated with the calling thread. Listeners of one transaction
     * are called in the order of their registration.
     *
     * @return whether the listener will be called; only {@link Registration#REGISTERED} says it will
     */
    Registration register(Listener listener);

    /** What became of a {@link Listener}. */
    enum Registration {

        /** The listener is registered: it is told of the completion of the transaction. */
        REGISTERED,

        /** No transaction is in progress on the calling thread. */
        NO_TRANSACTION,

        /** A transaction is in progress and takes no listener any more: marked rollback-only, or completing. */
        REFUSED
    }

    /** What the container does when a transaction completes. Its methods never throw. */
    interface Listener {

        /**
         * The transaction is about to commit. Called on the thread and in the context of that transaction, which can
         * still be marked rollback-only. Not called when the transaction rolls back without trying to commit.
         */
        void beforeCompletion();

        /**
         * The transaction completed. Called once, whatever the outcome.
         *
         * @param committed {@code true} when the transaction committed; {@code false} when it rolled back, or when its
         *                  outcome is unknown
         */
        void afterCompletion(boolean committed);
    }
}
