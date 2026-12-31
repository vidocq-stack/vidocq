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

import static org.junit.jupiter.api.Assertions.assertSame;

import java.net.URI;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;

/**
 * A header filter leaves a gRPC call as it is, through {@code Takeover.withHeaders}: rebuilt, the call was answered an
 * empty {@code 200} and never dispatched (BUG-20261213-13). Gzip leaves it alone too.
 */
class FilterKeepsGrpcDispatchTest {

    private static final Request REQUEST = new GetRequest();

    @Test
    void aHeaderFilterKeepsAGrpcDispatch() throws Exception {
        GrpcDispatch original = new GrpcDispatch(call -> {});

        Response response = Filter.addHeader("X-Frame-Options", "DENY")
                .apply(request -> original)
                .handle(REQUEST);

        assertSame(original, response);
    }

    @Test
    void aHeaderFilterKeepsAGrpcWebDispatch() throws Exception {
        GrpcWebDispatch original = new GrpcWebDispatch(call -> {}, GrpcWebDispatch.Mode.BINARY);

        Response response = Filter.addHeader("X-Frame-Options", "DENY")
                .apply(request -> original)
                .handle(REQUEST);

        assertSame(original, response);
    }

    @Test
    void gzipLeavesAGrpcDispatchAlone() throws Exception {
        GrpcDispatch original = new GrpcDispatch(call -> {});
        Request gzipRequest = new GetRequest(Headers.of("Accept-Encoding", "gzip"));

        Response response = Filter.gzip(0).apply(request -> original).handle(gzipRequest);

        assertSame(original, response);
    }

    /** A {@code GET /ws}. */
    private record GetRequest(Headers headers) implements Request {
        GetRequest() {
            this(Headers.empty());
        }

        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public String path() {
            return "/ws";
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/ws");
        }

        @Override
        public String query() {
            return null;
        }

        @Override
        public HttpVersion version() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public Body body() {
            return Body.empty();
        }

        @Override
        public Map<String, String> pathParams() {
            return Map.of();
        }

        @Override
        public Map<String, String> queryParams() {
            return Map.of();
        }
    }
}
