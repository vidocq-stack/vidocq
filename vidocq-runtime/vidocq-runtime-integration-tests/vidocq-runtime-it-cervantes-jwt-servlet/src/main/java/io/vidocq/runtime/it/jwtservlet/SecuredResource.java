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
package io.vidocq.runtime.it.jwtservlet;

import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.SecurityContext;

/** A resource that only MicroProfile JWT protects: no security constraint of the Foy deployment covers it. */
@Path("/secured")
public class SecuredResource {

    /** For the callers whose token holds the group {@code admin}. */
    @GET
    @Path("/admin")
    @RolesAllowed("admin")
    @Produces("text/plain")
    public String admin(@Context SecurityContext security) {
        return "admin for " + security.getUserPrincipal().getName();
    }

    /** For anyone. */
    @GET
    @Path("/open")
    @PermitAll
    @Produces("text/plain")
    public String open() {
        return "open";
    }
}
