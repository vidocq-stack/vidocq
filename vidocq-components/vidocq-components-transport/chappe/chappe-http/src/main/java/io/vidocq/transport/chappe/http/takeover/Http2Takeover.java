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

import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

/**
 * A {@link io.vidocq.transport.chappe.api.Takeover} that takes an HTTP/2 stream over: the protocol writes the response of the
 * stream itself, its head, data and trailers. The transport calls {@link #takeOver} on the stream's thread; over
 * HTTP/1.1 it answers {@code 505} instead.
 */
public interface Http2Takeover {

    /**
     * Whether the protocol reads the request body for as long as the exchange lives, as a streaming call does: the
     * body is then bounded neither by {@code readTimeout} nor by {@code maxRequestSize}, and only a stream idle both
     * ways for {@code streamIdleTimeout} is cut. Decided by the route that answered the takeover, never by the client.
     */
    boolean streamsRequestBody();

    /**
     * Serves the stream, until its response is complete.
     *
     * @throws IOException when the stream or the connection fails; the transport resets the stream
     */
    void takeOver(Http2Stream stream, HttpRequestImpl request, Http2Connection connection) throws IOException;
}
