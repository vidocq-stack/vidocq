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
package io.vidocq.jakartaee.vauban.resources;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The types the platform has a default resource for, as {@link ResourcePlatformDefaults} lists them. */
class ResourcePlatformDefaultsTest {

    @ParameterizedTest
    @CsvSource({
        "jakarta.transaction.UserTransaction, java:comp/UserTransaction",
        "jakarta.transaction.TransactionSynchronizationRegistry, java:comp/TransactionSynchronizationRegistry",
        "javax.sql.DataSource, java:comp/DefaultDataSource",
        "jakarta.enterprise.concurrent.ContextService, java:comp/DefaultContextService",
        "jakarta.enterprise.concurrent.ManagedExecutorService, java:comp/DefaultManagedExecutorService",
        "jakarta.enterprise.concurrent.ManagedScheduledExecutorService, java:comp/DefaultManagedScheduledExecutorService",
        "jakarta.enterprise.concurrent.ManagedThreadFactory, java:comp/DefaultManagedThreadFactory"
    })
    void aPlatformTypeHasADefaultName(String type, String name) {
        assertEquals(name, ResourcePlatformDefaults.nameOf(type));
    }

    @Test
    void anotherTypeHasNone() {
        assertEquals("", ResourcePlatformDefaults.nameOf("java.lang.Runnable"));
        assertEquals("", ResourcePlatformDefaults.nameOf(""));
    }
}
