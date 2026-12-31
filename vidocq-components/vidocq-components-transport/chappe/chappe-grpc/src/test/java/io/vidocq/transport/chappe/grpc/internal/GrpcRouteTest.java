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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.net.URI;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.grpc.GrpcHandler;

import org.junit.jupiter.api.Test;

/**
 * The negotiation of a gRPC route, on the {@code content-type} of the request: each variant the route serves gets
 * its takeover, any other 415; gRPC needs HTTP/2 (505 before any look at the type, as the {@code grpc} route of the
 * router did), gRPC-Web does not.
 */
class GrpcRouteTest {

    private static final GrpcHandler HANDLER = call -> {};

    private static Response answer(GrpcRoute route, HttpVersion version, String contentType) {
        return route.handle(
                new Post(version, contentType == null ? Headers.empty() : Headers.of("content-type", contentType)));
    }

    @Test
    void bothVariantsOnOneRoute() {
        var both = new GrpcRoute(HANDLER, true, true);

        assertInstanceOf(GrpcDispatch.class, answer(both, HttpVersion.HTTP_2, "application/grpc+proto"));
        assertEquals(
                GrpcWebDispatch.Mode.BINARY,
                assertInstanceOf(GrpcWebDispatch.class, answer(both, HttpVersion.HTTP_2, "application/grpc-web"))
                        .mode());
        assertEquals(
                GrpcWebDispatch.Mode.TEXT,
                assertInstanceOf(
                                GrpcWebDispatch.class,
                                answer(both, HttpVersion.HTTP_2, "Application/gRPC-Web-Text+proto"))
                        .mode());
        assertEquals(
                200,
                answer(both, HttpVersion.HTTP_1_1, "application/grpc-web")
                        .status()
                        .code());
        assertEquals(
                505,
                answer(both, HttpVersion.HTTP_1_1, "application/grpc").status().code());
        assertEquals(
                415,
                answer(both, HttpVersion.HTTP_2, "application/json").status().code());
        assertEquals(415, answer(both, HttpVersion.HTTP_2, null).status().code());
    }

    @Test
    void aGrpcRouteRefusesGrpcWeb() {
        var grpc = new GrpcRoute(HANDLER, true, false);

        assertEquals(
                415,
                answer(grpc, HttpVersion.HTTP_2, "application/grpc-web")
                        .status()
                        .code());
        assertEquals(
                505,
                answer(grpc, HttpVersion.HTTP_1_1, "application/grpc-web")
                        .status()
                        .code());
        assertInstanceOf(GrpcDispatch.class, answer(grpc, HttpVersion.HTTP_2, "application/grpc"));
    }

    @Test
    void aGrpcWebRouteRefusesGrpc() {
        var web = new GrpcRoute(HANDLER, false, true);

        assertEquals(
                415,
                answer(web, HttpVersion.HTTP_2, "application/grpc").status().code());
        assertEquals(415, answer(web, HttpVersion.HTTP_1_1, null).status().code());
        assertInstanceOf(GrpcWebDispatch.class, answer(web, HttpVersion.HTTP_2, "application/grpc-web"));
    }

    /** A {@code POST /svc/M} of this version and these headers. */
    private record Post(HttpVersion version, Headers headers) implements Request {
        @Override
        public HttpMethod method() {
            return HttpMethod.POST;
        }

        @Override
        public String path() {
            return "/svc/M";
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/svc/M");
        }

        @Override
        public String query() {
            return null;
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
