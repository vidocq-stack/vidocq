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
 * Jakarta WebSocket 2.2 through Foy: the {@code foy-websocket} module is part of the application, and the
 * {@code vidocq.websocket.allowed-origins} key reaches it as its servlet context init parameter, together with the
 * name of that key, which Foy's refusals and errors then print. The application
 * module requires {@code jakarta.websocket}.
 */
module io.vidocq.runtime.extensions.jakartaee.websocket {
    requires io.vidocq.runtime.spi;
    requires io.vidocq.runtime.extensions.jakartaee.foy;
    // Foy's initializer registers the endpoints; the application module reads the API through its own requires.
    requires io.vidocq.jakartaee.foy.websocket;
    // Parses the allowed origins like the native WebSocket upgrade does.
    requires io.vidocq.transport.chappe.api;
    // Re-exported: the endpoints of the application read the Chappe WebSocket API (Vidocq/vidocq#1241).
    requires transitive io.vidocq.transport.chappe.websocket;

    provides io.vidocq.runtime.spi.VidocqExtension
            with io.vidocq.runtime.extensions.jakartaee.websocket.FoyWebSocketExtension;
    provides io.vidocq.runtime.extensions.jakartaee.foy.spi.ServletInitParameters
            with io.vidocq.runtime.extensions.jakartaee.websocket.AllowedOriginsParameter;
}
