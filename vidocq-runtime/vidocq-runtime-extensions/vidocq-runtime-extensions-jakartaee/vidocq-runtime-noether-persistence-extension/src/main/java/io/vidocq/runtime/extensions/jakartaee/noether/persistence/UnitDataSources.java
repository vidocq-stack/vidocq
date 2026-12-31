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
package io.vidocq.runtime.extensions.jakartaee.noether.persistence;

import io.vidocq.jakartaee.noether.jpa.core.spi.ConnectionLimit;
import io.vidocq.jakartaee.noether.jpa.core.spi.PersistenceDescriptors.UnitTransactions;
import jakarta.persistence.PersistenceException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import javax.sql.DataSource;

/**
 * The data sources a persistence unit is handed, from the Mansart pools of the application.
 *
 * <ul>
 *   <li>A JTA unit takes the pool its {@code jta-data-source} names, {@code @Default} when it names none, wrapped so
 *       that its connections take part in the current transaction. Its {@code non-jta-data-source} is the pool that
 *       element names, else the same pool unwrapped: Noether allocates TABLE identifiers there, in transactions of
 *       their own, which a rollback of the caller must not undo.</li>
 *   <li>A RESOURCE_LOCAL unit takes the pool its {@code non-jta-data-source} names, {@code @Default} when it names
 *       none, as is. Without a {@code @Default} pool it keeps the connection settings of its descriptor; a
 *       {@code @Default} pool without a database, which the pool extension publishes when {@code vidocq.pool.url} is
 *       not set, counts as none for a unit that has a {@code jakarta.persistence.jdbc.url} (BUG-20261204-63).</li>
 * </ul>
 *
 * A named pool that does not exist refuses the unit, with the key that would create it. An element names a pool as
 * written, not a JNDI name: one that names a server's JNDI name, such as {@code java:app/jdbc/orders}, is refused
 * with the pool name to write instead, {@code jdbc/orders} (BUG-20261230-86).
 */
final class UnitDataSources {

    static final String JTA_DATA_SOURCE = "jakarta.persistence.jtaDataSource";
    static final String NON_JTA_DATA_SOURCE = "jakarta.persistence.nonJtaDataSource";

    private static final String JTA_ELEMENT = "jta-data-source";
    private static final String NON_JTA_ELEMENT = "non-jta-data-source";

    /** The namespaces a pool name drops from the JNDI name of a {@code @DataSourceDefinition} (Mansart). */
    private static final List<String> NAMESPACES =
            List.of("java:comp/env/", "java:module/", "java:app/", "java:global/");

    private static final String DEFAULT_DATA_SOURCE = "java:comp/DefaultDataSource";

    /** The pools of the application: the {@code @Named} ones and the {@code @Default} one. */
    interface Lookup {
        Optional<DataSource> named(String name);

        Optional<DataSource> byDefault();
    }

    private UnitDataSources() {
    }

    /**
     * The data source properties of the unit {@code unit}, to pass to {@code Persistence.createEntityManagerFactory},
     * and the {@link ConnectionLimit} of their pool when the configuration sets it (BUG-20261204-64).
     *
     * @param hasJdbcUrl whether the unit has a {@code jakarta.persistence.jdbc.url}
     * @param enlisting wraps a pool for a JTA unit
     * @throws PersistenceException if the unit names a pool that does not exist, or is JTA without any pool
     */
    static Map<String, Object> properties(String unit, UnitTransactions transactions, boolean hasJdbcUrl,
            Lookup pools, UnaryOperator<DataSource> enlisting) {
        Map<String, Object> properties = new HashMap<>();
        String nonJtaName = blankToNull(transactions.nonJtaDataSourceName());
        String jtaName = blankToNull(transactions.jtaDataSourceName());
        if (transactions.jta()) {
            DataSource pool = jtaName != null ? named(unit, JTA_ELEMENT, jtaName, pools)
                    : pools.byDefault().orElseThrow(() -> noDefaultPool(unit));
            properties.put(JTA_DATA_SOURCE, enlisting.apply(pool));
            properties.put(NON_JTA_DATA_SOURCE,
                    nonJtaName != null ? named(unit, NON_JTA_ELEMENT, nonJtaName, pools) : pool);
        } else if (nonJtaName != null) {
            properties.put(NON_JTA_DATA_SOURCE, named(unit, NON_JTA_ELEMENT, nonJtaName, pools));
        } else {
            pools.byDefault().filter(pool -> !hasJdbcUrl || hasDatabase(pool))
                    .ifPresent(pool -> properties.put(NON_JTA_DATA_SOURCE, pool));
        }
        // the transactions and the TABLE identifiers of a unit share one pool, unless a JTA unit names two
        boolean onePool = !transactions.jta() || nonJtaName == null || nonJtaName.equals(jtaName);
        if (onePool && properties.containsKey(NON_JTA_DATA_SOURCE)) {
            PoolLimits.of(transactions.jta() ? jtaName : nonJtaName)
                    .ifPresent(limit -> properties.put(ConnectionLimit.PROPERTY, limit));
        }
        return properties;
    }

    /** Whether a unit works on the connection settings of its descriptor: no pool is among its {@code properties}. */
    static boolean ownConnection(UnitTransactions transactions, Map<String, ?> properties) {
        return !transactions.jta() && !(properties.get(NON_JTA_DATA_SOURCE) instanceof DataSource);
    }

    /** Whether {@code pool} is open: without {@code vidocq.pool.url}, every call on the pool extension's bean fails. */
    private static boolean hasDatabase(DataSource pool) {
        try {
            pool.isWrapperFor(DataSource.class);
            return true;
        } catch (IllegalStateException _) {
            return false;
        } catch (SQLException _) {
            return true; // a data source that answers, whatever it says
        }
    }

    private static DataSource named(String unit, String element, String name, Lookup pools) {
        return pools.named(name).orElseThrow(() -> new PersistenceException("Persistence unit " + unit
                + " names the data source '" + name + "', and the application has no Mansart pool of that name: "
                + fix(element, name)));
    }

    /** What to write: the pool name of a JNDI name, or the declaration of the pool a plain name names. */
    private static String fix(String element, String name) {
        if (name.equals(DEFAULT_DATA_SOURCE)) {
            return "the " + element + " names a pool as written, not a JNDI name; leave the " + element
                    + " out for the default pool (vidocq.pool.url)";
        }
        for (String namespace : NAMESPACES) {
            if (name.startsWith(namespace) && name.length() > namespace.length()) {
                String pool = name.substring(namespace.length());
                return "the " + element + " names a pool as written, not a JNDI name: write <" + element + ">" + pool
                        + "</" + element + ">, the pool of @DataSourceDefinition(name = \"" + name
                        + "\") or of vidocq.pool." + pool + ".url";
            }
        }
        return "declare it with @VidocqDataSources(\"" + name + "\") and set vidocq.pool." + name + ".url"
                + " (vidocq.properties, -D or the environment)";
    }

    private static PersistenceException noDefaultPool(String unit) {
        return new PersistenceException("Persistence unit " + unit + " is JTA and names no jta-data-source, and the"
                + " application has no default Mansart pool: set vidocq.pool.url (vidocq.properties, -D or the"
                + " environment), or name a pool in the unit's jta-data-source");
    }

    private static String blankToNull(String name) {
        return name == null || name.isBlank() ? null : name.strip();
    }
}
