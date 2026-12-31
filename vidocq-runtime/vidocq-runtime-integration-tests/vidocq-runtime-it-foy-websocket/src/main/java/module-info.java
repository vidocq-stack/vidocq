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
module io.vidocq.runtime.it.foywebsocket {
    requires jakarta.websocket;
    requires io.vidocq.runtime.core;
    requires io.vidocq.runtime.extensions.jakartaee.foy;
    requires io.vidocq.runtime.extensions.jakartaee.websocket;
    requires io.vidocq.transport.chappe.api;

    // No exports, no opens. The test boots the runtime without the application layer that
    // `Vidocq.run` creates, so the module declares the generated providers itself: Foy creates the
    // endpoints from the companions its processor generates (BUG-20261223-40).
    provides io.vidocq.jakartaee.foy.spi.gen.WebComponent
            with io.vidocq.runtime.it.foywebsocket.AnnotatedEcho$$FoyComponent,
                    io.vidocq.runtime.it.foywebsocket.EchoEndpoint$$FoyComponent,
                    io.vidocq.runtime.it.foywebsocket.EndpointRegistrar$$FoyComponent,
                    io.vidocq.runtime.it.foywebsocket.InjectedEcho$$FoyComponent,
                    io.vidocq.runtime.it.foywebsocket.Relay$$FoyComponent,
                    io.vidocq.runtime.it.foywebsocket.RelayClient$$FoyComponent,
                    io.vidocq.runtime.it.foywebsocket.ViewEndpoint$$FoyComponent;
    provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider
            with io.vidocq.runtime.it.foywebsocket._VaubanComponents;
}
