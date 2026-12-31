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
package io.vidocq.runtime.examples.petstore;

import io.vidocq.runtime.junit.VidocqTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Extends the Vidocq/vidocq#97 coverage to this example: a {@code @Transactional} method that
 * writes a row and then throws must leave the row count unchanged.
 *
 * <p>{@code vidocq-runtime-petstore-example} shares the same dependency profile as {@code
 * vidocq-runtime-mansart-h2-example} — it depends on {@code vidocq-runtime-mansart-transactions-
 * extension} for {@code @Transactional} support, writes through Mansart Data repositories ({@link
 * PetRepository}) inside {@code @Transactional} service methods ({@link PetService}), and brings
 * no {@code mansart-transactions-jdbc} of its own. Before the fix, {@code mansart-data-cdi}'s
 * JDBC-to-JTA bridge ({@code io.vidocq.jakartaee.mansart.transactions.jdbc.ConnectionXAResource}) was never
 * on this application's module path either, for the same reason described on {@link
 * io.vidocq.runtime.examples.mansart.TransactionalRollbackTest}: the jar is an optional dependency
 * of {@code mansart-data-cdi} and neither Mansart extension this example depends on brought it in.
 * The fix makes {@code vidocq-runtime-mansart-transactions-extension} itself bring {@code
 * mansart-transactions-jdbc}, so this test proves the same shared fix also covers this example.
 *
 * <p>{@link PetService#createThenFailForTests()} is a package-private method added to the
 * example's existing {@code @Transactional}-writing service bean purely to give this test a unit
 * of work that writes and then fails. It carries no JAX-RS annotation, so Cassini never exposes it
 * as an endpoint.
 *
 * <p>{@code @VidocqTest} starts the application in the test JVM, on a free port, and injects its
 * beans: no HTTP call is needed to reproduce the defect, and the application's {@code module-info}
 * needs no {@code requires io.vidocq.runtime.core} (Vidocq/vidocq#1241).
 */
@VidocqTest
class TransactionalRollbackTest {

    @Inject
    PetRepository pets;

    @Inject
    PetService service;

    @Test
    void aWriteInsideAFailedTransactionIsRolledBack() {
        long before = pets.count();
        assertThrows(IllegalStateException.class, service::createThenFailForTests,
                "the unit of work must still throw, unwrapped, so the test proves a real "
                        + "rollback and not a swallowed failure");
        long after = pets.count();

        assertEquals(before, after,
                "a row written just before a thrown exception must not survive the "
                        + "transaction rollback (Vidocq/vidocq#97)");
    }
}
