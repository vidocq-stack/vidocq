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
package io.vidocq.transport.chappe.http.takeover;

import java.io.IOException;

/**
 * A {@link io.vidocq.transport.chappe.api.Takeover} that takes an HTTP/1.1 connection over: an Upgrade (RFC 9110 section 7.8).
 * The transport calls {@link #takeOver} once the request body is drained, on the connection's thread, and closes the
 * connection when it returns. Over HTTP/2 the transport answers {@code 505} instead.
 */
public interface Http1Takeover {

    /**
     * Writes the head of the upgrade and runs the protocol, until the connection is done.
     *
     * @param connection the connection, from the first byte after the request head
     * @throws IOException when the connection fails; the transport closes it
     */
    void takeOver(Http1Handover connection) throws IOException;
}
