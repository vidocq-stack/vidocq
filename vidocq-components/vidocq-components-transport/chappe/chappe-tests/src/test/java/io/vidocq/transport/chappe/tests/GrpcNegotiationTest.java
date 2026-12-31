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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.grpc.client.GrpcClient;
import io.vidocq.transport.chappe.grpc.client.GrpcResponse;
import io.vidocq.transport.chappe.grpc.client.GrpcWebClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * One gRPC route of {@link GrpcRoutes#grpcAndGrpcWeb} serves the gRPC clients over HTTP/2 and the gRPC-Web clients
 * (browsers) over HTTP/1.1 on the same path: the {@code content-type} of the request picks the variant. Two routes of
 * one path could not, the first answering every {@code POST}.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class GrpcNegotiationTest {

    private static final String SERVICE = "echo.EchoService";
    private static final String PATH = "/" + SERVICE + "/Echo";
    private static final byte[] HELLO = "hello".getBytes(StandardCharsets.UTF_8);

    private Server server;

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    private static void echo(GrpcCall call) throws java.io.IOException {
        call.send(call.receive());
        call.complete(GrpcStatus.OK, "");
    }

    private URI start(Router router) {
        server = Server.builder().port(0).handler(router).build();
        server.start();
        return URI.create("http://127.0.0.1:" + server.port());
    }

    @Test
    void oneRouteServesGrpcOverHttp2AndGrpcWebOverHttp1() throws Exception {
        URI target = start(Router.builder()
                .filter(Filter.addHeader("X-Frame-Options", "DENY"))
                .add(GrpcRoutes.grpcAndGrpcWeb(PATH, GrpcNegotiationTest::echo))
                .build());

        try (var client =
                GrpcClient.builder(target).deadline(Duration.ofSeconds(5)).build()) {
            GrpcResponse response = client.unary(SERVICE, "Echo", HELLO);
            assertTrue(response.isOk(), response.toString());
            assertArrayEquals(HELLO, response.message().orElseThrow());
        }
        var web = GrpcWebClient.builder()
                .baseUri(target)
                .httpClient(HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .build())
                .build()
                .unary(PATH, HELLO);
        assertTrue(web.isOk(), "status=" + web.status() + " message=" + web.message());
        assertArrayEquals(HELLO, web.firstMessage().orElseThrow());
    }
}
