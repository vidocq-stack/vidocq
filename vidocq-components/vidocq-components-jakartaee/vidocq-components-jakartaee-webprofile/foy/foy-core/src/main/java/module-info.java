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
module io.vidocq.jakartaee.foy.core {
    requires transitive io.vidocq.jakartaee.foy.api;
    requires transitive jakarta.servlet;
    requires static jakarta.cdi;
    requires static jakarta.annotation;
    requires java.xml;
    requires static java.net.http;

    // The contract of the HTTP transport: neutral, without a dependency, and free for another server to implement.
    // Chappe's protocols and engine stay out (foy-chappe brings the WebSocket one, see WebSocketTransport).
    requires io.vidocq.transport.chappe.api;

    uses io.vidocq.jakartaee.foy.spi.gen.WebComponent;
    uses jakarta.servlet.ServletContainerInitializer;
    uses io.vidocq.jakartaee.foy.spi.jsp.JspEngine;
    // ApplicationSources.providers runs ServiceLoader.load here for FoyChappeBoot.
    uses io.vidocq.jakartaee.foy.spi.cdi.CdiContextListeners;

    // The client of foy-websocket in a JVM without a web application; an application publishes its own as attributes.
    provides io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator
            with io.vidocq.jakartaee.foy.internal.gen.StandaloneComponentInstantiator;

    exports io.vidocq.jakartaee.foy.internal.async;
    exports io.vidocq.jakartaee.foy.internal.boot;
    exports io.vidocq.jakartaee.foy.internal.bridge;
    exports io.vidocq.jakartaee.foy.internal.container;
    exports io.vidocq.jakartaee.foy.internal.dispatcher;
    exports io.vidocq.jakartaee.foy.internal.error;
    exports io.vidocq.jakartaee.foy.internal.gen;
    exports io.vidocq.jakartaee.foy.internal.http;
    exports io.vidocq.jakartaee.foy.internal.listener;
    exports io.vidocq.jakartaee.foy.internal.security;
    exports io.vidocq.jakartaee.foy.internal.session;
    exports io.vidocq.jakartaee.foy.internal.webxml;
}
