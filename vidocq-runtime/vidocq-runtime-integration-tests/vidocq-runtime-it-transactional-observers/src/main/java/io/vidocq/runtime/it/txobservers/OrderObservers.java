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
package io.vidocq.runtime.it.txobservers;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;

/**
 * Records what became of each order. The observer before the completion writes in the transaction of the order; those
 * after it write in one of their own, where they look for the order.
 */
@ApplicationScoped
public class OrderObservers {

    @PersistenceContext
    EntityManager unit;

    @Inject
    Orders orders;

    @Inject
    AuditEntries audit;

    void beforeCompletion(@Observes(during = TransactionPhase.BEFORE_COMPLETION) OrderPlaced event) {
        write(event, "before completion");
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    void committed(@Observes(during = TransactionPhase.AFTER_SUCCESS) OrderPlaced event) {
        write(event, "committed, order " + found(event));
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    void rolledBack(@Observes(during = TransactionPhase.AFTER_FAILURE) OrderPlaced event) {
        write(event, "rolled back, order " + found(event));
    }

    private String found(OrderPlaced event) {
        boolean stored = switch (event.store()) {
            case UNIT -> unit.find(PlacedOrder.class, event.id()) != null;
            case REPOSITORY -> orders.findById(event.id()).isPresent();
        };
        return stored ? "found" : "missing";
    }

    private void write(OrderPlaced event, String outcome) {
        var entry = new AuditEntry(event.id(), outcome);
        switch (event.store()) {
            case UNIT -> unit.persist(entry);
            case REPOSITORY -> audit.save(entry);
        }
    }
}
