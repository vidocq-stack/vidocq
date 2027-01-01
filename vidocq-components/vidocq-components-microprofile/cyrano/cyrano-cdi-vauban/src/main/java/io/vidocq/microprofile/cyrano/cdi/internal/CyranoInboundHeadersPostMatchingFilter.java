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
package io.vidocq.microprofile.cyrano.cdi.internal;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.Dependent;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;

/**
 * Keeps the headers of the request again once the resource is matched and the filters of the application that run
 * after the match have left them as they are. The request context of those filters owns a copy of the headers, so that
 * the snapshot {@link CyranoInboundHeadersFilter} took before the match does not follow what they remove or replace:
 * a header one of them took away would still be propagated to the clients the resource calls. It runs last among
 * them; the snapshot before the match stays for the clients that the filters bound before the match call.
 */
@Provider
@Priority(Integer.MAX_VALUE)
@Dependent
public class CyranoInboundHeadersPostMatchingFilter implements ContainerRequestFilter {

    @Override
    public void filter(ContainerRequestContext request) {
        InboundHeaders.keep(request.getHeaders());
    }
}
