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
package io.vidocq.runtime.it.foyservlet;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;

/** No scope on purpose: the REST codegen bundle runs Cassini's extension, which makes it @RequestScoped. */
@Path("/items")
public class ItemsResource {
    @GET
    @Produces("text/plain")
    public String items() {
        return "rest";
    }

    /** Where the request comes from, as the REST API says it: the base URI, the request URI, whether it is secure. */
    @GET
    @Path("/where")
    @Produces("text/plain")
    public String where(@Context UriInfo uriInfo, @Context SecurityContext security) {
        return uriInfo.getBaseUri() + "|" + uriInfo.getRequestUri() + "|" + security.isSecure();
    }
}
