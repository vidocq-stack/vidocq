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
 * How a protocol module runs on Chappe's transport, once a route answered a {@link io.vidocq.transport.chappe.api.Takeover}.
 * <p>
 * The transport recognises a takeover by these interfaces alone, never by the type of a protocol: an
 * {@link io.vidocq.transport.chappe.http.takeover.Http1Takeover} takes an HTTP/1.1 connection over, an
 * {@link io.vidocq.transport.chappe.http.takeover.Http2Takeover} an HTTP/2 stream. The package is exported to Chappe's protocol
 * modules only: it is not a public API, and changes with the transport.
 */
package io.vidocq.transport.chappe.http.takeover;
