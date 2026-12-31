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
package io.vidocq.jakartaee.vauban.core.event;

import io.vidocq.jakartaee.vauban.api.TransactionNotifier;
import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import jakarta.enterprise.event.TransactionPhase;

import java.util.List;
import java.util.function.Consumer;

/**
 * The transactional observers of one event, waiting for the completion of the transaction it was fired in (CDI 4.1
 * §9.4.5). Each is called in its phase, in the order of the list, which is their priority order. As §9.5 requires, an
 * exception one throws is logged and changes neither the outcome of the transaction nor the notification of the others:
 * an observer that wants a rollback calls {@code setRollbackOnly()} before completion.
 */
final class DeferredObservers implements TransactionNotifier.Listener {

    /**
     * The transaction provider of a deployment that has none: no transaction is ever in progress. Here and not in
     * {@link EventDispatcher}, which every start initializes.
     */
    static final TransactionNotifier NO_TRANSACTIONS = _ -> TransactionNotifier.Registration.NO_TRANSACTION;

    private static final System.Logger LOG = System.getLogger(DeferredObservers.class.getName());

    private final Consumer<ObserverDescriptor> call;
    /** Volatile: a transaction manager may complete a transaction on another thread than the one that fired. */
    @SuppressWarnings("java:S3077") // the list is immutable
    private volatile List<ObserverDescriptor> waiting;

    /**
     * @param observers the transactional observers of the event, by priority
     * @param call      notifies one of them of the event
     */
    DeferredObservers(List<ObserverDescriptor> observers, Consumer<ObserverDescriptor> call) {
        this.waiting = List.copyOf(observers);
        this.call = call;
    }

    /** Lets the observers go: the event was aborted, and none of them may be called (§9.5). */
    void cancel() {
        waiting = List.of();
    }

    @Override
    public void beforeCompletion() {
        notifyIn(TransactionPhase.BEFORE_COMPLETION, null);
    }

    @Override
    public void afterCompletion(boolean committed) {
        notifyIn(TransactionPhase.AFTER_COMPLETION,
                committed ? TransactionPhase.AFTER_SUCCESS : TransactionPhase.AFTER_FAILURE);
        waiting = List.of();
    }

    /** Notifies the observers of either phase, together: their priority decides, not their phase. */
    private void notifyIn(TransactionPhase phase, TransactionPhase outcome) {
        for (var observer : waiting) {
            var during = TransactionPhase.valueOf(observer.transactionPhase());
            if (during == phase || during == outcome) {
                notifyOne(observer);
            }
        }
    }

    @SuppressWarnings("java:S1181") // an Error of an observer must not leave the transaction half completed
    private void notifyOne(ObserverDescriptor observer) {
        try {
            call.accept(observer);
        } catch (RuntimeException | Error thrown) {
            LOG.log(System.Logger.Level.WARNING, "The transactional observer " + observer.declaringClass().value() + "."
                    + observer.methodName() + " (" + observer.transactionPhase() + ") threw. The outcome of the"
                    + " transaction does not change, and the other observers are notified.", thrown);
        }
    }
}
