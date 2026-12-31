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
module io.vidocq.jakartaee.foy.websocket {
    requires jakarta.websocket;
    requires jakarta.servlet;
    requires io.vidocq.jakartaee.foy.api;
    provides jakarta.servlet.ServletContainerInitializer with io.vidocq.jakartaee.foy.websocket.WebSocketInitializer;
    provides jakarta.websocket.server.ServerEndpointConfig.Configurator with io.vidocq.jakartaee.foy.websocket.DefaultConfigurator;
    provides io.vidocq.jakartaee.foy.spi.gen.WebComponent with io.vidocq.jakartaee.foy.websocket.FoyUpgradeHandlerComponent,
            io.vidocq.jakartaee.foy.websocket.WebSocketInitializerComponent;
    provides jakarta.websocket.ContainerProvider with io.vidocq.jakartaee.foy.websocket.FoyContainerProvider;

    // A client without a web application: foy-core provides the first, foy-chappe the second.
    uses io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
    uses io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
}
