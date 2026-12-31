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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.Takeover;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;
import io.vidocq.transport.chappe.http.takeover.Http2Takeover;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The HTTP/1.1 transport refuses a takeover it cannot run: a stream takeover, which needs the streams of HTTP/2, gets
 * 505, as a gRPC call over HTTP/1.1 did; a takeover no protocol runs gets 500. (The connection takeovers that it runs,
 * a WebSocket and the generic upgrade, are covered by the WebSocket and upgrade tests.)
 */
class Http1TakeoverRefusalTest {

    private Server server;

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    /** A takeover of HTTP/2 streams only. */
    private record StreamOnly() implements Takeover, Http2Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.OK;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return this;
        }

        @Override
        public boolean streamsRequestBody() {
            return false;
        }

        @Override
        public void takeOver(Http2Stream stream, HttpRequestImpl request, Http2Connection connection) {
            throw new AssertionError("never over HTTP/1.1");
        }
    }

    /** A takeover no protocol runs. */
    private record Orphan() implements Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.OK;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return this;
        }
    }

    @Test
    void aStreamTakeoverAnswers505AndAnOrphan500() throws Exception {
        server = Server.builder()
                .port(0)
                .handler(Router.builder()
                        .get("/stream", _ -> new StreamOnly())
                        .get("/orphan", _ -> new Orphan())
                        .build())
                .build();
        server.start();
        var client =
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        URI base = URI.create("http://127.0.0.1:" + server.port());

        assertEquals(505, get(client, base.resolve("/stream")));
        assertEquals(500, get(client, base.resolve("/orphan")));
    }

    private static int get(HttpClient client, URI uri) throws Exception {
        return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }
}
