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
package io.vidocq.transport.chappe.grpc.internal;

import java.io.IOException;
import java.util.Objects;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.Takeover;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;
import io.vidocq.transport.chappe.http.takeover.Http2Takeover;

/**
 * Marker response telling the HTTP/2 transport that a gRPC call must be dispatched
 * to a {@link GrpcHandler}.
 * <p>
 * Built by the routes of {@code GrpcRoutes} and run by
 * {@code chappe-http} through its takeover interface. A normal application does not need
 * to instantiate it directly.
 *
 * @param handler the handler the call is dispatched to
 */
public record GrpcDispatch(GrpcHandler handler) implements Takeover, Http2Takeover {

    public GrpcDispatch {
        Objects.requireNonNull(handler, "handler");
    }

    @Override
    public StatusCode status() {
        return StatusCode.OK;
    }

    @Override
    public Headers headers() {
        return Headers.empty();
    }

    /** A gRPC call writes its own response headers: the filter's are not written (BUG-20261213-13). */
    @Override
    public GrpcDispatch withHeaders(Headers headers) {
        return this;
    }

    /** A gRPC call streams its request for as long as it lives, each message bounded by the gRPC layer. */
    @Override
    public boolean streamsRequestBody() {
        return true;
    }

    @Override
    public void takeOver(Http2Stream stream, HttpRequestImpl request, Http2Connection connection) throws IOException {
        // GrpcCallImpl handles the initial headers, the DATA, the trailers and the half-close.
        GrpcCallImpl.run(new GrpcCallImpl(stream, request, connection), handler);
    }
}
