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

import io.vidocq.jakartaee.vauban.naming.Binder;
import io.vidocq.jakartaee.vauban.naming.JndiBindings;
import io.vidocq.jakartaee.vauban.naming.JndiTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.literal.NamedLiteral;
import javax.sql.DataSource;

/** The names the tests bind, as an application would declare them. */
@ApplicationScoped
public class TestNames implements JndiBindings {

    @Override
    public void bind(Binder binder) {
        binder.bind("java:comp/env/jdbc/orders", JndiTarget.bean(DataSource.class, NamedLiteral.of("orders")))
                .bind("java:comp/env/jdbc/audit", JndiTarget.bean(DataSource.class, NamedLiteral.of("audit")))
                // the derived default name of ResourceBean#byConvention
                .bind("java:comp/env/io.vidocq.jakartaee.vauban.resources.ResourceBean/byConvention",
                        JndiTarget.bean(DataSource.class, NamedLiteral.of("orders")))
                // the derived default name of ResourceBean#setProperty
                .bind("java:comp/env/io.vidocq.jakartaee.vauban.resources.ResourceBean/property",
                        JndiTarget.bean(DataSource.class, NamedLiteral.of("orders")));
    }
}
