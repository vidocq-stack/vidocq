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
module io.vidocq.jakartaee.foy.chappe {
    requires transitive io.vidocq.jakartaee.foy.api;
    requires io.vidocq.jakartaee.foy.core;
    requires io.vidocq.transport.chappe.api;
    requires io.vidocq.transport.chappe.websocket;
    requires jakarta.servlet;
    // FoyChappeBoot.Builder.beanManager is optional: without it Foy deploys without CDI, and the CDI API stays
    // provided in the POM (BUG-20261123-56).
    requires static jakarta.cdi;

    exports io.vidocq.jakartaee.foy.chappe;

    uses io.vidocq.jakartaee.foy.spi.cdi.CdiContextListeners;

    // The client of foy-websocket in a JVM without a web application; an application publishes its own as an attribute.
    provides io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector
            with io.vidocq.jakartaee.foy.chappe.websocket.ChappeWebSocketConnector;
}
