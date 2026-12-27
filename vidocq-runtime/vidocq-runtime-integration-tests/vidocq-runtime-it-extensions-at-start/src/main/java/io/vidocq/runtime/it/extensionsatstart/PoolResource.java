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
package io.vidocq.runtime.it.extensionsatstart;

import jakarta.annotation.Resource;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * The {@code @Resource} sites of the packaged application: the default pool, bound, and a name nothing binds.
 * The test launches the application with {@code vidocq.resources.unbound=null} so the unbound site injects
 * {@code null} and the boot proceeds, and once with the default {@code fail} so the start is refused.
 */
@Path("/pool")
public class PoolResource {

    @Resource(lookup = "java:comp/DefaultDataSource")
    DataSource pool;

    @Resource(lookup = "java:comp/env/jdbc/absent")
    DataSource absent;

    @GET
    @Produces("text/plain")
    public String pool() throws SQLException {
        if (pool == null) {
            return "missing";
        }
        try (var connection = pool.getConnection()) {
            return connection.isValid(1) ? "pooled" : "invalid";
        }
    }

    @GET
    @Path("/absent")
    @Produces("text/plain")
    public String absent() {
        return absent == null ? "null" : "set";
    }
}
