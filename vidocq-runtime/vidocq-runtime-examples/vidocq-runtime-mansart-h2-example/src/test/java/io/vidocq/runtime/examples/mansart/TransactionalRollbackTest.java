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
package io.vidocq.runtime.examples.mansart;

import io.vidocq.runtime.junit.VidocqTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Reproduces Vidocq/vidocq#97: a {@code @Transactional} method that writes a row and then throws
 * must leave the row count unchanged.
 *
 * <p>Before the fix, {@code mansart-data-cdi}'s JDBC-to-JTA bridge
 * ({@code io.vidocq.jakartaee.mansart.transactions.jdbc.ConnectionXAResource}, shipped in
 * {@code mansart-transactions-jdbc}) was never on this application's module path — the jar is an
 * optional dependency of {@code mansart-data-cdi} and neither Mansart extension this example
 * depends on brought it in. Every repository call then took its own autocommit connection: the
 * {@code @Transactional} interceptor still began and rolled back a JTA transaction, but no JDBC
 * connection was ever enlisted in it, so the write from
 * {@code ProductResource.saveThenFailForTests()} survived (row count 3 -&gt; 4). The fix makes
 * {@code vidocq-runtime-mansart-transactions-extension} bring {@code mansart-transactions-jdbc}
 * itself, so this test boots the real application exactly as the documentation recommends it and
 * proves the row count is unchanged.
 *
 * <p>{@code ProductResource.saveThenFailForTests()} is a package-private method added to the
 * example's existing {@code @Transactional}-writing resource bean purely to give this test a unit
 * of work that writes and then fails. It carries no JAX-RS annotation, so Cassini never exposes it
 * as an endpoint.
 *
 * <p>{@code @VidocqTest} starts the application in the test JVM, in the {@code test} launch mode and
 * on a free port, and injects its beans: no HTTP call is needed to reproduce the defect, and the
 * application's {@code module-info} needs no {@code requires io.vidocq.runtime.core}
 * (Vidocq/vidocq#1241).
 */
@VidocqTest
class TransactionalRollbackTest {

    @Inject
    ProductRepository products;

    @Inject
    ProductResource resource;

    @Test
    void aWriteInsideAFailedTransactionIsRolledBack() {
        long before = products.count();
        assertThrows(IllegalStateException.class, resource::saveThenFailForTests,
                "the unit of work must still throw, unwrapped, so the test proves a real "
                        + "rollback and not a swallowed failure");
        long after = products.count();

        assertEquals(before, after,
                "a row written just before a thrown exception must not survive the "
                        + "transaction rollback (Vidocq/vidocq#97)");
    }
}
