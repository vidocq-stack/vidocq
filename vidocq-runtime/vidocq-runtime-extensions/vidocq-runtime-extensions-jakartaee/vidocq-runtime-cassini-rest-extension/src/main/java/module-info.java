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
import io.vidocq.runtime.extensions.jakartaee.cassini.CassiniExtension;
import io.vidocq.runtime.extensions.jakartaee.cassini.CassiniMountHandlerProvider;

module io.vidocq.runtime.extensions.jakartaee.cassini {
    requires transitive io.vidocq.runtime.spi;
    requires io.vidocq.runtime.extensions.essentials.chappe;
    requires io.vidocq.jakartaee.vauban.core;

    // Re-exported: the application and the sources Cassini generates read the API through this module
    // (Vidocq/vidocq#1241); it brings jakarta.ws.rs with it.
    requires transitive io.vidocq.jakartaee.cassini.api;
    // The application's generated JSON-B bindings implement io.vidocq.jakartaee.champollion.jsonb.spi.JsonbBinding: an
    // application that requires this module reads Champollion's SPI.
    requires transitive io.vidocq.jakartaee.champollion.jsonb;
    // Champollion's registry of the container's JSON-B adapters and serializers: brought into the module graph.
    requires io.vidocq.jakartaee.champollion.jsonb.cdi;
    // Its Vauban glue, the components that run the registry without reflection: brought into the module graph.
    requires io.vidocq.jakartaee.champollion.jsonb.cdi.vauban;
    // The @ApplicationPath descriptors cassini-processor generates (Vidocq/vidocq#219).
    uses io.vidocq.jakartaee.cassini.spi.gen.ApplicationDescriptor;
    requires io.vidocq.jakartaee.cassini.chappe;
    requires io.vidocq.jakartaee.cassini.cdi.vauban;
    // Maintenance API only (CassiniMaintenance.resetDiscoveryCaches on hot reload)
    requires io.vidocq.jakartaee.cassini.core;

    requires io.vidocq.transport.chappe.api;
    requires jakarta.cdi;
    requires jakarta.annotation;

    exports io.vidocq.runtime.extensions.jakartaee.cassini;

    // What the rest panel of the -dev module reads (Vidocq/vidocq#143); no other module sees it.
    exports io.vidocq.runtime.extensions.jakartaee.cassini.live
            to io.vidocq.runtime.extensions.jakartaee.cassini.dev;

    provides io.vidocq.runtime.spi.VidocqExtension
            with CassiniExtension;

    provides io.vidocq.runtime.extensions.essentials.chappe.spi.MountHandlerProvider
            with CassiniMountHandlerProvider;
}
