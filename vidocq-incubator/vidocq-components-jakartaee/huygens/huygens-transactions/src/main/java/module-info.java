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

/**
 * The Transaction context provider of Jakarta Concurrency (PLAN.md H6): a
 * {@link jakarta.enterprise.concurrent.spi.ThreadContextProvider} of type
 * {@code "Transaction"} over the standard {@code jakarta.transaction} API — APIs
 * only, no dependency on any transaction manager implementation.
 *
 * <p>The {@code jakarta.transaction} requires is deliberately not {@code static}:
 * without the Transactions API this module does not resolve, so its provider never
 * enters a {@link java.util.ServiceLoader} scan — a provider class that failed to
 * load would break the whole scan of every other provider. The CDI requires is
 * transitive through {@code jakarta.transaction}; without a CDI container the
 * provider captures nothing (no {@code TransactionManager} bean, no transaction
 * context in the deployment).
 */
module io.vidocq.huygens.transactions {
    requires jakarta.transaction;
    requires jakarta.concurrency;

    provides jakarta.enterprise.concurrent.spi.ThreadContextProvider
            with io.vidocq.huygens.transactions.TransactionThreadContextProvider;
}
