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
module io.vidocq.jakartaee.cassini.core {
    requires transitive io.vidocq.jakartaee.cassini.api;
    requires transitive jakarta.ws.rs;
    requires static jakarta.annotation;
    requires static jakarta.inject;

    requires static jakarta.xml.bind;
    requires static jakarta.activation;
    requires jakarta.json;
    requires jakarta.json.bind;

    requires static java.net.http;
    requires java.xml;
    requires java.logging;

    // Maintenance API for hosts that hot-reload the application in the same JVM
    // (Vidocq dev mode, layer re-creation) — the only unqualified export of this module.
    exports io.vidocq.jakartaee.cassini.runtime;

    exports io.vidocq.jakartaee.cassini.internal
            to io.vidocq.jakartaee.cassini.tck,
               io.vidocq.jakartaee.cassini.testing,
               io.vidocq.jakartaee.cassini.client,
               io.vidocq.jakartaee.cassini.maven.plugin;
    exports io.vidocq.jakartaee.cassini.internal.gen
            to io.vidocq.jakartaee.cassini.tck,
               io.vidocq.jakartaee.cassini.maven.plugin;
    exports io.vidocq.jakartaee.cassini.internal.context
            to io.vidocq.jakartaee.cassini.tck;
    exports io.vidocq.jakartaee.cassini.internal.filter
            to io.vidocq.jakartaee.cassini.tck,
               io.vidocq.jakartaee.cassini.testing;
    exports io.vidocq.jakartaee.cassini.internal.multipart
            to io.vidocq.jakartaee.cassini.tck;
    exports io.vidocq.jakartaee.cassini.internal.runtime
            to io.vidocq.jakartaee.cassini.tck,
               io.vidocq.jakartaee.cassini.chappe,
               io.vidocq.jakartaee.cassini.jdkhttp,
               io.vidocq.jakartaee.cassini.servlet,
               io.vidocq.jakartaee.cassini.client;
    exports io.vidocq.jakartaee.cassini.internal.transport
            to io.vidocq.jakartaee.cassini.tck;

    // No opens: every transport extends CassiniRuntimeDelegate through the
    // qualified export above — the reflective shims that needed deep access
    // are gone (CASSINI-003 unification).

    provides io.vidocq.jakartaee.cassini.spi.http.CassiniStack.BuilderFactory
            with io.vidocq.jakartaee.cassini.internal.CassiniStackBuilderFactory;

    // ServiceLoader-registered, build-time generated dispatch metadata. An application that
    // `provides ResourceAdapter with <Class>$$CassiniAdapter` (and likewise RouteProvider) lets the
    // module system instantiate the providers from its CLOSED resource package, so cassini-core
    // never reflects into it — no `opens`, no `exports` required (AdapterRegistry / RouteRegistry).
    uses io.vidocq.jakartaee.cassini.spi.gen.ResourceAdapter;
    uses io.vidocq.jakartaee.cassini.spi.gen.RouteProvider;
    uses io.vidocq.jakartaee.cassini.spi.gen.ProviderDescriptor;
    uses io.vidocq.jakartaee.cassini.spi.security.LocatorGuard;

    // Jakarta REST 4.0 §4.1.2: the Feature and DynamicFeature service providers of the application, which the stack
    // registers unless its Application sets jakarta.ws.rs.loadServices to false (FeatureServices).
    uses jakarta.ws.rs.core.Feature;
    uses jakarta.ws.rs.container.DynamicFeature;

    // jakarta.ws.rs.ext.RuntimeDelegate provided by cassini-chappe or
    // cassini-jdk-http (transport-specific for SeBootstrap). Cassini-core
    // does not expose its CassiniRuntimeDelegate via ServiceLoader to avoid
    // a collision: that is the role of the active transport adapter, which a delegate
    // without a server (cassini-client, cassini-servlet) looks up for SeBootstrap.
    uses jakarta.ws.rs.ext.RuntimeDelegate;
}
