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
package io.vidocq.jakartaee.cassini.it.vauban;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;

/**
 * A normal-scoped resource whose bean has {@link Tagged} and no {@code @Default}: served through its client proxy,
 * and its {@code @Context} field is set on the instance behind it (CASSINI-064).
 */
@Path("/tagged-request")
@RequestScoped
@Tagged
public class TaggedRequestResource {

    @Inject
    Formats formats;

    @Context
    UriInfo uriInfo;

    @PostConstruct
    void created() {
        Lifecycles.created(TaggedRequestResource.class);
    }

    @PreDestroy
    void destroyed() {
        Lifecycles.destroyed(TaggedRequestResource.class);
    }

    @GET
    @Produces(MediaType.TEXT_PLAIN)
    public String get() {
        return uriInfo.getPath() + ":" + formats.answer();
    }
}
