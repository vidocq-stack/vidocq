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

import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import jakarta.enterprise.inject.UnsatisfiedResolutionException;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import java.util.Map;

/**
 * The {@code "Transaction"} context provider (PLAN.md H6): captures the JTA
 * transaction associated with the submitting thread and applies it on the
 * execution thread, over the standard {@link TransactionManager} API — no
 * dependency on any implementation.
 *
 * <p>The manager is looked up as a CDI bean ({@code CDI.current()}), the way the
 * Vidocq runtime exposes it; a deployment without a {@code TransactionManager}
 * bean — or without a CDI container — has no transaction context, and every
 * snapshot is a no-op so the application still starts and runs.
 *
 * <p><b>Propagated</b> ({@link #currentContext(Map)}): the submitter's transaction
 * is resumed on the execution thread for the duration of the task. The spec
 * javadoc of {@link ContextServiceDefinition#TRANSACTION} leaves this propagation
 * optional for providers; it is implemented here because the standard
 * suspend/resume contract carries it, with one constraint to know: the same
 * transaction is then associated with two threads at once until the task
 * finishes, so a task must not complete a transaction its submitter still owns.
 *
 * <p><b>Cleared</b> ({@link #clearedContext(Map)}): any transaction present on the
 * execution thread is suspended for the duration of the task and resumed after —
 * the exact semantic the spec javadoc defines, equivalent to the
 * {@code ManagedTask.TRANSACTION} execution property with value {@code SUSPEND}.
 */
public final class TransactionThreadContextProvider implements ThreadContextProvider {

    /** This provider's context-type identifier, the spec constant. */
    public static final String TYPE = ContextServiceDefinition.TRANSACTION;

    @Override
    public String getThreadContextType() {
        return TYPE;
    }

    @Override
    public ThreadContextSnapshot currentContext(Map<String, String> props) {
        TransactionManager manager = transactionManager();
        if (manager == null) {
            return NoOpSnapshot.INSTANCE;
        }
        try {
            return new TxSnapshot(manager, manager.getTransaction());
        } catch (SystemException e) {
            throw new IllegalStateException("cannot read the transaction of the submitting thread", e);
        }
    }

    @Override
    public ThreadContextSnapshot clearedContext(Map<String, String> props) {
        TransactionManager manager = transactionManager();
        if (manager == null) {
            return NoOpSnapshot.INSTANCE;
        }
        return new TxSnapshot(manager, null);
    }

    /**
     * The {@code TransactionManager} bean of the running container, or {@code null}
     * when there is none: no CDI container, or no bean of that type.
     */
    private static TransactionManager transactionManager() {
        try {
            return CDI.current().select(TransactionManager.class).get();
        } catch (IllegalStateException | UnsatisfiedResolutionException e) {
            return null;
        }
    }
}
