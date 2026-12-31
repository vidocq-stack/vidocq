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

import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.spi.AlterableContext;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.TransactionScoped;

import java.lang.annotation.Annotation;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * CDI {@link AlterableContext} for {@link TransactionScoped} — instances live exactly as long
 * as the underlying transaction.
 *
 * <p>Storage is keyed by the active {@link Transaction} (one map per TX, computed lazily on
 * first {@code @TransactionScoped} bean access). At completion, an auto-registered
 * {@link Synchronization} destroys every {@code @TransactionScoped} instance attached to the
 * TX before dropping the map.
 *
 * <p>Why not store via {@link jakarta.transaction.TransactionSynchronizationRegistry#putResource}
 * — TSR exposes the resources publicly, while CDI scope state must stay opaque to user code.
 * Keeping a private map is also faster (no boxing of Contextual into an arbitrary key).
 */
public final class TransactionScopedContext implements AlterableContext {

    private final ConcurrentMap<Transaction, ConcurrentMap<Contextual<?>, Holder<?>>> store =
            new ConcurrentHashMap<>();

    /**
     * Public no-arg constructor — required by the CDI 4.1 BCE
     * {@code MetaAnnotations.addContext(scope, isNormal, contextClass)} API which instantiates the
     * context via reflection. The {@link TransactionManager} is resolved lazily via
     * {@link MansartTransactionsProducer#tm()} (the same singleton the CDI producer publishes).
     */
    public TransactionScopedContext() {
        // nothing to initialise: the transaction manager is looked up on each call
    }

    private TransactionManager tm() {
        return MansartTransactionsProducer.tm();
    }

    @Override
    public Class<? extends Annotation> getScope() {
        return TransactionScoped.class;
    }

    @Override
    public boolean isActive() {
        try {
            return isActive(tm().getStatus());
        } catch (SystemException _) {
            return false;
        }
    }

    private static boolean isActive(int status) {
        return status == Status.STATUS_ACTIVE || status == Status.STATUS_MARKED_ROLLBACK;
    }

    @Override
    public <T> T get(Contextual<T> contextual, CreationalContext<T> creationalContext) {
        Transaction tx = requireActiveTx();
        ConcurrentMap<Contextual<?>, Holder<?>> map = store.computeIfAbsent(tx, this::registerCleanup);
        @SuppressWarnings("unchecked")
        Holder<T> existing = (Holder<T>) map.get(contextual);
        if (existing != null) return existing.instance;
        if (creationalContext == null) return null;
        T instance = contextual.create(creationalContext);
        map.put(contextual, new Holder<>(instance, creationalContext));
        return instance;
    }

    @Override
    public <T> T get(Contextual<T> contextual) {
        Transaction tx = requireActiveTx();
        ConcurrentMap<Contextual<?>, Holder<?>> map = store.get(tx);
        if (map == null) return null;
        @SuppressWarnings("unchecked")
        Holder<T> h = (Holder<T>) map.get(contextual);
        return h == null ? null : h.instance;
    }

    @Override
    public void destroy(Contextual<?> contextual) {
        Transaction tx = requireActiveTx();
        ConcurrentMap<Contextual<?>, Holder<?>> map = store.get(tx);
        if (map == null) return;
        Holder<?> h = map.remove(contextual);
        if (h != null) destroyHolder(contextual, h);
    }

    private ConcurrentMap<Contextual<?>, Holder<?>> registerCleanup(Transaction tx) {
        ConcurrentMap<Contextual<?>, Holder<?>> map = new ConcurrentHashMap<>();
        // Interposed: a transaction marked rollback-only takes it too, so its beans are always
        // destroyed (MANSART-063).
        MansartTransactionsProducer.tm().registerInterposedSynchronization(tx, new Synchronization() {
            @Override public void beforeCompletion() { /* no-op */ }
            @Override public void afterCompletion(int status) {
                ConcurrentMap<Contextual<?>, Holder<?>> dead = store.remove(tx);
                if (dead == null) return;
                dead.forEach((c, h) -> destroyHolder(c, h));
            }
        });
        return map;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void destroyHolder(Contextual c, Holder h) {
        try {
            c.destroy(h.instance, h.creationalContext);
        } catch (RuntimeException _) {
            // Spec §6.3.4 — destroy must not propagate ; we swallow per-bean to ensure
            // sibling beans still get a chance to release.
        }
    }

    private Transaction requireActiveTx() {
        try {
            Transaction tx = tm().getTransaction();
            // Complete, a transaction stays bound to the thread while its synchronizations are told: its beans are
            // destroyed by then, and an observer notified after the completion finds no scope.
            if (tx == null || !isActive(tx.getStatus())) {
                throw new ContextNotActiveException(
                        "@TransactionScoped accessed outside an active transaction");
            }
            return tx;
        } catch (SystemException e) {
            throw new ContextNotActiveException(e.getMessage());
        }
    }

    private record Holder<T>(T instance, CreationalContext<T> creationalContext) {}
}
