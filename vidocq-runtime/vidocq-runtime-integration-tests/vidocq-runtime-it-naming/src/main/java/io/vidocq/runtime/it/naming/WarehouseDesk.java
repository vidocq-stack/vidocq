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
package io.vidocq.runtime.it.naming;

import jakarta.annotation.Resource;
import jakarta.annotation.sql.DataSourceDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import javax.sql.DataSource;

/** A bean on the data sources of {@code web.xml} and of a web fragment. The first replaces the one it defines itself. */
@ApplicationScoped
@DataSourceDefinition(name = "java:app/jdbc/warehouse", className = "org.h2.jdbcx.JdbcDataSource",
        url = "jdbc:h2:mem:vidocq-it-naming-replaced")
public class WarehouseDesk {

    @Resource(lookup = "java:app/jdbc/warehouse")
    private DataSource looked;

    private final DataSource injected;
    private final DataSource returns;

    /** For the client proxy. */
    WarehouseDesk() {
        this(null, null);
    }

    @Inject
    public WarehouseDesk(@Named("jdbc/warehouse") DataSource injected, @Named("jdbc/returns") DataSource returns) {
        this.injected = injected;
        this.returns = returns;
    }

    public DataSource looked() {
        return looked;
    }

    public DataSource injected() {
        return injected;
    }

    public DataSource returns() {
        return returns;
    }
}
