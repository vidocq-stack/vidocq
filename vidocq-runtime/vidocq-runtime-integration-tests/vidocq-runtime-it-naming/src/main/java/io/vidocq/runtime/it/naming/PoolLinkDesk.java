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
import jakarta.enterprise.context.ApplicationScoped;

import javax.sql.DataSource;

/**
 * A bean whose class-level references link to names no {@code vidocq.naming.*} key declares, as on an application
 * server: the pool {@code audit} by its name, the default pool, and the pool of the {@code @DataSourceDefinition} of
 * {@link ShippingDesk}. The pools answer these names; the field reaches one of them through its link.
 */
@ApplicationScoped
@Resource(name = "jdbc/linked-audit", lookup = "java:comp/env/audit", type = DataSource.class)
@Resource(name = "jdbc/linked-default", lookup = "java:comp/DefaultDataSource", type = DataSource.class)
@Resource(name = "jdbc/linked-shipping", lookup = "java:app/jdbc/shipping", type = DataSource.class)
public class PoolLinkDesk {

    @Resource(name = "jdbc/linked-audit")
    private DataSource audit;

    public DataSource audit() {
        return audit;
    }
}
