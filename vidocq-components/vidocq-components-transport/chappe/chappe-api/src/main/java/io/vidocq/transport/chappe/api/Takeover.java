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
package io.vidocq.transport.chappe.api;

/**
 * A response the transport does not write as an HTTP message: it hands the exchange over to a protocol.
 * <p>
 * Two kinds exist, and the transport tells them apart; nothing else needs to:
 * <ul>
 *   <li>a <b>connection takeover</b>, an HTTP/1.1 Upgrade (RFC 9110 section 7.8): the transport writes a head,
 *       {@link #status()} and {@link #headers()} (normally {@code 101 Switching Protocols}), then the protocol owns
 *       the connection. {@link ConnectionUpgrade} is the generic one; a WebSocket handshake is another. HTTP/2 has no
 *       Upgrade (RFC 9113 section 8.6): it answers {@code 505 HTTP Version Not Supported};</li>
 *   <li>a <b>stream takeover</b>: the protocol writes its own response on the stream, head, body and trailers, as a
 *       gRPC call does over HTTP/2; {@link #status()} and {@link #headers()} are not written. Over HTTP/1.1 it answers
 *       {@code 505}.</li>
 * </ul>
 * <p>
 * A takeover comes from the protocol that serves it, through the routes it adds to a {@link Router}
 * ({@link Router.Builder#add(Routes)}): an application does not implement this interface. {@link ConnectionUpgrade} is
 * the generic connection takeover, for a protocol of your own over an HTTP/1.1 Upgrade. A takeover no protocol of the
 * transport runs is answered {@code 500}, never written as a plain response.
 * <h2>Filters</h2>
 * A filter that changes the headers of a response must keep a takeover a takeover: it calls
 * {@link #withHeaders(Headers)} instead of rebuilding the response, or the transport writes a plain response and
 * the protocol never runs. The header helpers of {@link Filter} do so; {@link Filter#gzip()} and the HSTS header of a
 * TLS listener leave a takeover as it is.
 */
public interface Takeover extends Response {

    /**
     * This takeover with {@code headers} as the headers of its head, for a filter that adds or removes some. A
     * connection takeover keeps them, but for those its protocol writes itself (a WebSocket drops {@code Upgrade},
     * {@code Sec-WebSocket-Accept}...); a stream takeover, whose protocol writes its own response, returns itself.
     *
     * @param headers the headers the head should carry
     * @return a takeover of the same protocol, with the same handler
     * @throws IllegalArgumentException if a header cannot be written in the head (see {@link ConnectionUpgrade})
     */
    Takeover withHeaders(Headers headers);

    /** A takeover has no body: the protocol writes what follows the head. */
    @Override
    default Body body() {
        return Body.empty();
    }
}
