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
 * Public API of the Chappe HTTP server.
 * <p>
 * Defines the main interfaces: {@code Server}, {@code Handler},
 * {@code Request}, {@code Response}, {@code Router}.
 */
module io.vidocq.transport.chappe.api {
    exports io.vidocq.transport.chappe.api;
    // ChappeSettings and what reads them: listeners, TLS, trusted proxies, limits, mounts.
    exports io.vidocq.transport.chappe.api.settings;
    // Header field syntax shared with the transport (CHAPPE-008); not public API.
    exports io.vidocq.transport.chappe.api.internal to
            io.vidocq.transport.chappe.core,
            io.vidocq.transport.chappe.http,
            io.vidocq.transport.chappe.websocket,
            io.vidocq.transport.chappe.grpc;

    uses io.vidocq.transport.chappe.api.ServerProvider;
}
