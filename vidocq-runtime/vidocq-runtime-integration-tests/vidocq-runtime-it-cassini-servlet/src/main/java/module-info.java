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
module io.vidocq.runtime.it.restservlet {
    requires io.vidocq.runtime.core;
    requires io.vidocq.runtime.extensions.jakartaee.foy;
    requires io.vidocq.runtime.extensions.jakartaee.cassini;
    requires io.vidocq.runtime.extensions.microprofile.knock;
    // REST as a Servlet of the Foy deployment: with Foy, vidocq.rest.mode=auto resolves to servlet.
    requires io.vidocq.jakartaee.cassini.servlet;

    // cassini-servlet creates the @ApplicationPath application by reflection, for the Servlet it registers.
    exports io.vidocq.runtime.it.restservlet to io.vidocq.jakartaee.cassini.servlet;

    // No other exports, no opens: the processors generate in-module code that ServiceLoader finds, the REST adapter,
    // routes and @ApplicationPath descriptor (Cassini codegen bundle) and the instantiation and injection of the
    // beans (Vauban). The test boots the runtime without the application layer that `Vidocq.run` creates, so the
    // module declares the providers itself.
    provides io.vidocq.jakartaee.cassini.spi.gen.ResourceAdapter
            with io.vidocq.runtime.it.restservlet.BasketResource$$CassiniAdapter, io.vidocq.runtime.it.restservlet.ItemsResource$$CassiniAdapter;
    provides io.vidocq.jakartaee.cassini.spi.gen.ApplicationDescriptor
            with io.vidocq.runtime.it.restservlet.ItemsApplication$$CassiniApplication;
    provides io.vidocq.jakartaee.cassini.spi.gen.RouteProvider
            with io.vidocq.runtime.it.restservlet.BasketResource$$CassiniRoutes, io.vidocq.runtime.it.restservlet.ItemsResource$$CassiniRoutes;
    // The servlet and the filter of the Foy deployment (foy-processor, through the Servlet codegen bundle).
    provides io.vidocq.jakartaee.foy.spi.gen.WebComponent
            with io.vidocq.runtime.it.restservlet.BasketServlet$$FoyComponent, io.vidocq.runtime.it.restservlet.RestPathFilter$$FoyComponent;
    provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider
            with io.vidocq.runtime.it.restservlet._VaubanComponents;
}
