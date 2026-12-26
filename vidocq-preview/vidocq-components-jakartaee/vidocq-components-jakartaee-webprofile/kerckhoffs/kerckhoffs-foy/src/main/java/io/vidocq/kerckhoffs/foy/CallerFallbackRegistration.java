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
package io.vidocq.kerckhoffs.foy;

import io.vidocq.foy.spi.security.CurrentRequest;
import io.vidocq.kerckhoffs.api.CallerContext;
import jakarta.enterprise.inject.spi.EventContext;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.event.Startup;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Registers the request-derived caller as the {@link CallerContext} fallback at
 * deployment start, so a container that captures the caller on a request thread
 * (a managed executor submission, huygens PLAN.md H6) reads the principal of the
 * request being served — and a thread without any request reads none.
 */
public final class CallerFallbackRegistration implements SyntheticObserver<Startup> {

    @Override
    public void observe(EventContext<Startup> event, Parameters params) {
        CallerContext.fallback(() -> CurrentRequest.get().map(HttpServletRequest::getUserPrincipal));
    }
}
