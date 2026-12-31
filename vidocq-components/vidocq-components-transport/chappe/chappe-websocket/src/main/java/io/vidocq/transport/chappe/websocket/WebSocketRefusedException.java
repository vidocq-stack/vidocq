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
package io.vidocq.transport.chappe.websocket;

import java.io.IOException;
import java.io.Serial;

/**
 * The server answered the handshake of a {@link WebSocketClient} with another status than {@code 101}: it can be
 * reached, and does not open a WebSocket there.
 */
public final class WebSocketRefusedException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final int status;

    /**
     * @param origin the scheme, the host and the port of the server: the path and the query may carry a secret
     * @param status the status of its answer
     */
    public WebSocketRefusedException(String origin, int status) {
        super("The server at " + origin + " refused the WebSocket handshake with status " + status + " (101 expected)");
        this.status = status;
    }

    /** The status of the server's answer. */
    public int status() {
        return status;
    }
}
