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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

import java.util.List;
import java.util.Map;

/**
 * Named pools another extension declares, such as one that reads the {@code <data-source>}s of {@code web.xml}. A glue
 * module provides it ({@code provides … with}): this extension opens, closes, suspends and reports these pools as its
 * own, and does not know where they come from.
 *
 * <p>The configuration keeps the last word, as over a {@code @DataSourceDefinition}: a configured
 * {@code vidocq.pool.<name>.url} leaves the declaration out whole, any other key replaces that value alone. A
 * declaration leaves the {@code @DataSourceDefinition} of the same pool out whole.
 *
 * <p>The {@code @Named} {@link javax.sql.DataSource} bean of the pool is not the provider's to give at start: the
 * processor {@code vidocq-runtime-mansart-pool-datasources-codegen} generates it at build.
 */
@FunctionalInterface
public interface PoolDeclarations {

    /**
     * The pools of the application, asked once at each start.
     *
     * @param application the class loader of the application
     */
    List<Declaration> declared(ClassLoader application);

    /**
     * A pool.
     *
     * @param origin     what declares it, as a message names it, such as {@code <data-source>}
     * @param name       its absolute JNDI name, such as {@code java:app/jdbc/orders}: the pool {@code jdbc/orders}
     * @param values     what is set among {@code url}, {@code user}, {@code password}, {@code minPoolSize},
     *                   {@code maxPoolSize} and {@code maxIdleTime} in seconds, by these names, those of
     *                   {@code @DataSourceDefinition}
     * @param properties the properties of its driver
     */
    record Declaration(String origin, String name, Map<String, String> values, Map<String, String> properties) {

        public Declaration {
            values = Map.copyOf(values);
            properties = Map.copyOf(properties);
        }

        /** What declares it and its name, never a value, which may be a password. */
        @Override
        public String toString() {
            return "Declaration[" + origin + " " + name + "]";
        }
    }
}
