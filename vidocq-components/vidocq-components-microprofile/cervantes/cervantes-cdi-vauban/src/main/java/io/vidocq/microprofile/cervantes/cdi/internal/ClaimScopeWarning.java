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
package io.vidocq.microprofile.cervantes.cdi.internal;

import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.spi.EventContext;

/**
 * Warns, at each start of the application, about the claims its beans keep longer than the request they come from
 * (BUG-20261205-55).
 *
 * <p>{@code CervantesClaimExtension} finds them and registers this class as a synthetic observer of {@link Startup},
 * with what it found in a parameter: a container may run its extensions when the application builds and not again
 * when it starts (Vidocq/vauban#288), and the warning is for whoever reads the log of the application.</p>
 */
public final class ClaimScopeWarning implements SyntheticObserver<Startup> {

    /** Parameter: where each claim is injected, and the bean that holds it. */
    public static final String KEPT_CLAIMS = "keptClaims";

    private static final System.Logger LOG = System.getLogger(ClaimScopeWarning.class.getName());

    private static final String[] NONE = new String[0];

    @Override
    public void observe(EventContext<Startup> event, Parameters params) {
        String[] keptClaims = params.get(KEPT_CLAIMS, String[].class, NONE);
        LOG.log(System.Logger.Level.WARNING, () -> "@Claim injected by value in a bean that outlives the request: the"
                + " claim is read once, when the bean is created, and every later caller gets the one of the first."
                + " Inject a ClaimValue<T>, a Provider<T>, an Instance<T> or the JsonWebToken instead, or make the bean"
                + " @RequestScoped:\n - " + String.join("\n - ", keptClaims));
    }
}
