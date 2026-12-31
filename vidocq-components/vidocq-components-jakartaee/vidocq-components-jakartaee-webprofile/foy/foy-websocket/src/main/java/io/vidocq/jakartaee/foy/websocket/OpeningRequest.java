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
package io.vidocq.jakartaee.foy.websocket;

import jakarta.servlet.http.HttpSession;

import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.util.List;
import java.util.Map;

/**
 * What a session keeps of the request that opened its connection.
 *
 * @param uri            the absolute URI, {@code ws} or {@code wss}, query string included
 * @param queryString    the query string as received, {@code null} for none
 * @param parameters     the request parameters
 * @param pathParameters the path variables of the endpoint, by name
 * @param principal      the user of the request, {@code null} for none
 * @param login          the HTTP session that holds the login of the request, {@code null} for none
 *                       ({@link HandshakeRequestImpl#authenticatingHttpSession()}): its end ends the principal and
 *                       closes the WebSocket session with 1008 (Jakarta WebSocket 2.2 section 7.2)
 * @param logouts        how many times {@code login} had logged out by then: a logout the container counts after it,
 *                       before the watch registers, still closes the session (BUG-20261219-49)
 * @param localAddress   the local address of the connection, {@code null} when it is not known
 */
record OpeningRequest(URI uri, String queryString, Map<String, List<String>> parameters,
                      Map<String, String> pathParameters, Principal principal, HttpSession login, long logouts,
                      InetSocketAddress localAddress) {
}
