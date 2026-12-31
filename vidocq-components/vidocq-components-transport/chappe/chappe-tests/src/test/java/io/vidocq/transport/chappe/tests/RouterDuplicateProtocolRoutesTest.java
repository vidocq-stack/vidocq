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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;

import org.junit.jupiter.api.Test;

/**
 * The duplicate check of {@link Router.Builder#build()} on the routes of the protocol modules: {@code grpcAndGrpcWeb}
 * is one registration and passes, while {@code grpc} and {@code grpcWeb} on one path are two {@code POST} routes of
 * one pattern, the second never reached, and are refused; a WebSocket route is a {@code GET} route like another.
 */
class RouterDuplicateProtocolRoutesTest {

    private static final String PATH = "/echo.EchoService/Echo";

    @Test
    void grpcAndGrpcWebOnOnePathIsOneRegistration() {
        assertNotNull(Router.builder()
                .add(GrpcRoutes.grpcAndGrpcWeb(PATH, call -> {}))
                .post("/other", _ -> Response.ok("ok"))
                .build());
    }

    @Test
    void grpcAndGrpcWebAsTwoRegistrationsOfOnePathIsRefused() {
        var builder = Router.builder().add(GrpcRoutes.grpc(PATH, call -> {})).add(GrpcRoutes.grpcWeb(PATH, call -> {}));

        var e = assertThrows(IllegalStateException.class, builder::build);

        assertTrue(e.getMessage().contains("POST " + PATH), e.getMessage());
    }

    @Test
    void grpcOnTheSamePathUnderTwoGroupPrefixesIsAccepted() {
        assertNotNull(Router.builder()
                .group("/a", g -> g.add(GrpcRoutes.grpc(PATH, call -> {})))
                .group("/b", g -> g.add(GrpcRoutes.grpc(PATH, call -> {})))
                .build());
    }

    @Test
    void aWebSocketRouteAndAnHttpGetOfOnePathAreRefused() {
        var builder = Router.builder()
                .get("/chat/{room}", _ -> Response.ok("page"))
                .add(WebSocketRoutes.webSocket("/chat/{id}", new WebSocketHandler() {}));

        var e = assertThrows(IllegalStateException.class, builder::build);

        assertTrue(e.getMessage().contains(HttpMethod.GET + " /chat/{id}"), e.getMessage());
    }

    @Test
    void aWebSocketRouteAndAGrpcRouteOnOnePathAreAccepted() {
        assertNotNull(Router.builder()
                .add(WebSocketRoutes.webSocket("/x", new WebSocketHandler() {}))
                .add(GrpcRoutes.grpc("/x", call -> {}))
                .build());
    }
}
