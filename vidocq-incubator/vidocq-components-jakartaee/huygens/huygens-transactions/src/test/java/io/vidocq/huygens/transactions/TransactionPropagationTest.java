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

import io.vidocq.huygens.core.Huygens;
import io.vidocq.vauban.core.container.VaubanContainer;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * H6 (PLAN.md) end to end: the provider discovered through {@link java.util.ServiceLoader}
 * looks the {@code TransactionManager} bean up through {@code CDI.current()} on a real
 * Vauban container, and a managed executor propagates or clears the transaction
 * association of the submitting thread.
 */
class TransactionPropagationTest {

    @Test
    void theDefaultExecutorClearsTheTransactionContextAndTheSubmitterKeepsIt() throws Exception {
        try (var container = VaubanContainer.builder().addBeanClass(FakeTransactionManager.class).build()) {
            TransactionManager manager = container.select(TransactionManager.class);
            manager.begin();
            Transaction mine = manager.getTransaction();
            ManagedExecutorService executor = Huygens.defaultManagedExecutorService();
            try {
                var seen = new AtomicReference<Transaction>();
                executor.submit(() -> {
                    seen.set(manager.getTransaction());
                    return null;
                }).get(5, TimeUnit.SECONDS);

                // Spec defaults of @ContextServiceDefinition: cleared = {TRANSACTION}.
                assertNull(seen.get(), "the spec-default treatments clear the Transaction context");
                assertSame(mine, manager.getTransaction(), "the submitting thread kept its transaction");
            } finally {
                executor.close();
                manager.rollback();
            }
        }
    }

    @Test
    void aPropagatingExecutorRunsTheTaskInTheSubmittersTransaction() throws Exception {
        try (var container = VaubanContainer.builder().addBeanClass(FakeTransactionManager.class).build()) {
            TransactionManager manager = container.select(TransactionManager.class);
            manager.begin();
            Transaction mine = manager.getTransaction();
            // Propagation must be asked for explicitly: the spec defaults clear Transaction.
            ManagedExecutorService executor = Huygens.managedExecutorService(
                    Set.of(TransactionThreadContextProvider.TYPE), Set.of(), Set.of());
            try {
                var seen = new AtomicReference<Transaction>();
                executor.submit(() -> {
                    seen.set(manager.getTransaction());
                    return null;
                }).get(5, TimeUnit.SECONDS);

                assertSame(mine, seen.get(), "the task ran in the submitter's transaction");
                assertSame(mine, manager.getTransaction(), "the submitting thread kept its transaction");
            } finally {
                executor.close();
                manager.rollback();
            }
        }
    }

    @Test
    void aClearedContextServiceRunsTheTaskWithNoTransaction() throws Exception {
        try (var container = VaubanContainer.builder().addBeanClass(FakeTransactionManager.class).build()) {
            TransactionManager manager = container.select(TransactionManager.class);
            manager.begin();
            Transaction mine = manager.getTransaction();
            ContextService service = Huygens.defaultContextService(Set.of(), Set.of(TransactionThreadContextProvider.TYPE),
                    Set.of());
            var seen = new AtomicReference<Transaction>();
            Thread thread = Thread.ofVirtual().start(() -> service.contextualRunnable(() -> {
                try {
                    seen.set(manager.getTransaction());
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).run());
            thread.join(TimeUnit.SECONDS.toMillis(5));

            assertNull(seen.get(), "the cleared context suspends the transaction for the task");
            assertSame(mine, manager.getTransaction(), "the submitting thread kept its transaction");
            manager.rollback();
        }
    }

    @Test
    void aDeploymentWithoutATransactionManagerRunsUnchanged() throws Exception {
        try (var _ = VaubanContainer.builder().build()) {
            ManagedExecutorService executor = Huygens.defaultManagedExecutorService();
            try {
                assertEquals("ok", executor.submit(() -> "ok").get(5, TimeUnit.SECONDS),
                        "no TransactionManager bean: the provider is a no-op and the executor runs");
            } finally {
                executor.close();
            }
        }
    }
}
