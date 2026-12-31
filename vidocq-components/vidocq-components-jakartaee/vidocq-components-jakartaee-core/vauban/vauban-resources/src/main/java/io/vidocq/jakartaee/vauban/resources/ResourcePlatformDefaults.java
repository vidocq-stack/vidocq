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

import java.util.Map;

/**
 * The name of the default resource the Jakarta EE platform gives a type: what a {@code @Resource} site of that type
 * that gives no name gets when nothing binds its derived name (Jakarta EE Platform 11 §5.10 and §5.11 for the
 * transaction objects, §5.19 for the data source, §5.21 for the concurrency objects).
 *
 * <p>The types are matched by name: this module depends on none of their APIs.
 */
final class ResourcePlatformDefaults {

    private static final Map<String, String> NAMES = Map.of(
            "jakarta.transaction.UserTransaction", "java:comp/UserTransaction",
            "jakarta.transaction.TransactionSynchronizationRegistry",
            "java:comp/TransactionSynchronizationRegistry",
            "javax.sql.DataSource", "java:comp/DefaultDataSource",
            "jakarta.enterprise.concurrent.ContextService", "java:comp/DefaultContextService",
            "jakarta.enterprise.concurrent.ManagedExecutorService", "java:comp/DefaultManagedExecutorService",
            "jakarta.enterprise.concurrent.ManagedScheduledExecutorService",
            "java:comp/DefaultManagedScheduledExecutorService",
            "jakarta.enterprise.concurrent.ManagedThreadFactory", "java:comp/DefaultManagedThreadFactory");

    private ResourcePlatformDefaults() {
    }

    /**
     * The name of the platform default resource of a type.
     *
     * @param type the binary name of the type
     * @return the absolute {@code java:} name, or empty when the platform has no default for the type
     */
    static String nameOf(String type) {
        return NAMES.getOrDefault(type, "");
    }
}
