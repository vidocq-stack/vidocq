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
 * Implementation of the HTTP/1.1 (RFC 9112) and HTTP/2 (RFC 9113) protocols.
 */
module io.vidocq.transport.chappe.http {
    requires io.vidocq.transport.chappe.api;

    // The transport has no public API in 1.x (#685): its classes (HttpConnection, HttpRequestImpl, SslHandler, the
    // HTTP/2 connection, stream, framing and HPACK) change freely, and only Chappe's own modules read them: the
    // server of chappe-core, the HTTP/2 protocol of chappe-grpc, the gRPC client, which frames HTTP/2 itself, and the
    // WebSocket client, which opens its connections with ClientTransport.
    exports io.vidocq.transport.chappe.http to
            io.vidocq.transport.chappe.core,
            io.vidocq.transport.chappe.grpc,
            io.vidocq.transport.chappe.websocket;
    exports io.vidocq.transport.chappe.http.h2 to
            io.vidocq.transport.chappe.core,
            io.vidocq.transport.chappe.grpc,
            io.vidocq.transport.chappe.grpc.client;

    // What the server of chappe-core shares between its connections, for it alone, and what the packages of this
    // module share (HostSyntax, RequestTargets); the HTTP/2 field syntax, which the gRPC client checks responses with.
    exports io.vidocq.transport.chappe.http.internal to
            io.vidocq.transport.chappe.core,
            io.vidocq.transport.chappe.grpc,
            io.vidocq.transport.chappe.grpc.client,
            io.vidocq.transport.chappe.websocket;

    // How a protocol module takes a connection or a stream over (Router.Builder#add, Takeover): for Chappe's protocol
    // modules only, not a public API.
    exports io.vidocq.transport.chappe.http.takeover to
            io.vidocq.transport.chappe.grpc,
            io.vidocq.transport.chappe.websocket;
}
