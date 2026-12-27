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

/**
 * A bean that defines its data source, as on an application server: {@code vidocq.properties} says nothing of it, and
 * the environment gives the password.
 */
@ApplicationScoped
@DataSourceDefinition(name = "java:app/jdbc/shipping", className = "org.h2.jdbcx.JdbcDataSource",
        url = ShippingDesk.URL, user = "sa", maxPoolSize = 3, properties = "DB_CLOSE_DELAY=-1")
public class ShippingDesk {

    static final String URL = "jdbc:h2:mem:vidocq-it-naming-shipping";

    @Resource(lookup = "java:app/jdbc/shipping")
    private DataSource looked;

    private final DataSource injected;

    /** For the client proxy. */
    ShippingDesk() {
        this(null);
    }

    @Inject
    public ShippingDesk(@Named("jdbc/shipping") DataSource injected) {
        this.injected = injected;
    }

    public DataSource looked() {
        return looked;
    }

    public DataSource injected() {
        return injected;
    }
}
