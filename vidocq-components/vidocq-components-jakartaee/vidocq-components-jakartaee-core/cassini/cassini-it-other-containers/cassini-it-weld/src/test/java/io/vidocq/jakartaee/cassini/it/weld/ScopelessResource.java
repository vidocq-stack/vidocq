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
package io.vidocq.jakartaee.cassini.it.weld;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * A resource that declares no scope: {@code CassiniScopeExtension} makes it {@code @RequestScoped}, on Weld as on
 * Vauban (CASSINI-063). With no bean-defining annotation, only a test that names it deploys it.
 */
@Path("/scopeless")
public class ScopelessResource {

    @Inject
    Formats formats;

    @PostConstruct
    void created() {
        Lifecycles.created(ScopelessResource.class);
    }

    @PreDestroy
    void destroyed() {
        Lifecycles.destroyed(ScopelessResource.class);
    }

    @GET
    @Produces(MediaType.TEXT_PLAIN)
    public String get() {
        return "scopeless:" + formats.answer();
    }
}
