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
package io.vidocq.transport.chappe.grpc;

import java.util.Objects;

import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Routes;
import io.vidocq.transport.chappe.grpc.internal.GrpcRoute;

/**
 * The gRPC routes a {@link Router} adds, one {@code POST} route per pattern; the {@code content-type} of the request
 * picks the variant:
 * <pre>{@code
 * Router.builder()
 *     .add(GrpcRoutes.grpc("/echo.EchoService/Echo", echo))            // gRPC clients, HTTP/2
 *     .add(GrpcRoutes.grpcAndGrpcWeb("/shop.Cart/*", cart))            // and browsers, on the same paths
 *     .build();
 * }</pre>
 * <ul>
 *   <li><b>gRPC</b>, {@code application/grpc[+proto|+json...]}: HTTP/2 only, {@code 505 HTTP Version Not Supported}
 *       otherwise. The stream is handed over to the call, which streams both ways.</li>
 *   <li><b>gRPC-Web</b> (PROTOCOL-WEB.md, for browsers), {@code application/grpc-web} (binary) or
 *       {@code application/grpc-web-text} (Base64, each chunk on its own): over HTTP/2 and HTTP/1.1, the trailers
 *       written inline as a DATA frame of prefix {@code 0x80}.</li>
 *   <li>Any other {@code content-type}, or a variant the route does not serve: {@code 415 Unsupported Media Type}.</li>
 * </ul>
 * The same {@link GrpcHandler} serves every variant: it receives the messages decoded and does not know which one its
 * client speaks; serialising them (protobuf, JSON...) is its job. Two routes of the same pattern do not combine: the
 * first one answers, so serve both variants of a path with {@link #grpcAndGrpcWeb}.
 */
public final class GrpcRoutes {

    private GrpcRoutes() {}

    /** A route that serves gRPC on {@code pattern}, over HTTP/2. */
    public static Routes grpc(String pattern, GrpcHandler handler) {
        return route(pattern, new GrpcRoute(handler, true, false));
    }

    /** A route that serves gRPC-Web on {@code pattern}, over HTTP/2 and HTTP/1.1. */
    public static Routes grpcWeb(String pattern, GrpcHandler handler) {
        return route(pattern, new GrpcRoute(handler, false, true));
    }

    /** A route that serves gRPC and gRPC-Web on {@code pattern}, the {@code content-type} of the request deciding. */
    public static Routes grpcAndGrpcWeb(String pattern, GrpcHandler handler) {
        return route(pattern, new GrpcRoute(handler, true, true));
    }

    private static Routes route(String pattern, GrpcRoute route) {
        Objects.requireNonNull(pattern, "pattern");
        return router -> router.route(HttpMethod.POST, pattern, route);
    }
}
