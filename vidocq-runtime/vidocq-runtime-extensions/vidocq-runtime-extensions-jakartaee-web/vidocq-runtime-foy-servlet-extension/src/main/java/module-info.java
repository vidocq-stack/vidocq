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
import io.vidocq.runtime.extensions.jakartaee.web.foy.FoyExtension;

module io.vidocq.runtime.extensions.jakartaee.web.foy {
    requires transitive io.vidocq.runtime.spi;
    requires io.vidocq.runtime.extensions.essentials.chappe;
    requires io.vidocq.foy.chappe;
    // Re-exported: the application and the components Foy generates read it; it brings the Servlet API with it
    // (Vidocq/vidocq#1241).
    requires transitive io.vidocq.foy.api;
    requires io.vidocq.chappe.api;
    requires jakarta.servlet;
    requires jakarta.cdi;
    // The deployed context carries the descriptor's environment entries (VidocqServletContext.envEntries).
    requires io.vidocq.foy.core;
    // The environment entries answer their java:comp/env names through this provider bean.
    requires io.vidocq.vauban.naming;
    // The generated _VaubanComponents implements VaubanComponentProvider (Vidocq/vidocq#1175).
    requires io.vidocq.vauban.api;

    // The runtime reaches the extension through the services below only; the dev panel, which only
    // vidocq:dev adds, reads the live mounts.
    exports io.vidocq.runtime.extensions.jakartaee.web.foy.live
            to io.vidocq.runtime.extensions.jakartaee.web.foy.dev;

    // The extensions that complete a deployed application before its first request (the Pages extension) or
    // contribute context init parameters to it (the WebSocket extension).
    exports io.vidocq.runtime.extensions.jakartaee.web.foy.spi
            to io.vidocq.runtime.extensions.jakartaee.web.ibarra,
               io.vidocq.runtime.extensions.jakartaee.web.kerckhoffs,
               io.vidocq.runtime.extensions.jakartaee.web.websocket;
    uses io.vidocq.runtime.extensions.jakartaee.web.foy.spi.ServletAuthentication;
    uses io.vidocq.runtime.extensions.jakartaee.web.foy.spi.ServletDeploymentListener;
    uses io.vidocq.runtime.extensions.jakartaee.web.foy.spi.ServletInitParameters;

    provides io.vidocq.runtime.spi.VidocqExtension
            with FoyExtension;

    provides io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider
            with io.vidocq.runtime.extensions.jakartaee.web.foy.FoyMountHandlerProvider;

    // The descriptor's environment entries, registered once the application is deployed.
    provides io.vidocq.runtime.extensions.jakartaee.web.foy.spi.ServletDeploymentListener
            with io.vidocq.runtime.extensions.jakartaee.web.foy.EnvEntriesDeploymentListener;

    // EnvEntriesProvider is created in-module by the generated provider: no `opens` to the container.
    provides io.vidocq.vauban.api.VaubanComponentProvider
            with io.vidocq.runtime.extensions.jakartaee.web.foy._VaubanComponents;
}
