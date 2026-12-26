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

import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/** The REST resource of the application: it injects a configuration value, a rest client and the {@link Work}. */
@Path("/ping")
public class PingResource {

    @Inject
    @ConfigProperty(name = "acme.greeting", defaultValue = "pong")
    String greeting;

    @Inject
    @RestClient
    GreetingClient client;

    @Inject
    Work work;

    @Inject
    Items items;

    @GET
    @Produces("text/plain")
    public String ping() {
        return greeting + ' ' + work.run();
    }

    /** Only a token of the group {@code admin} reaches it: MicroProfile JWT. */
    @GET
    @Path("/admin")
    @RolesAllowed("admin")
    @Produces("text/plain")
    public String admin() {
        return "admin";
    }
}
