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
/**
 * Vidocq Runtime wrapper that activates Cervantes (MicroProfile JWT 2.2)
 * via its standard SPIs (BCE CDI 4.1 + @Provider JAX-RS beans).
 *
 * <p>Transitively re-exports Cervantes modules (api, core, cdi.vauban,
 * cassini) so that they are visible on the module-path of a jlink image
 * Vidocq. The {@code BuildCompatibleExtension} is cervantes-cdi-vauban's own, which that module
 * declares itself: this module adds none.</p>
 */
module io.vidocq.runtime.extensions.microprofile.cervantes {
    requires transitive io.vidocq.microprofile.cervantes.api;
    requires transitive io.vidocq.microprofile.cervantes.core;
    requires transitive io.vidocq.microprofile.cervantes.cdi.vauban;
    requires transitive io.vidocq.microprofile.cervantes.jaxrs;

    // The MicroProfile Config API, which this extension reads its keys through and an application's
    // @Inject @ConfigProperty needs. The implementation is the application's own extension, config-ravel by
    // default (Vidocq/vidocq#925).
    requires transitive org.eclipse.microprofile.config;

    requires jakarta.cdi;
}
