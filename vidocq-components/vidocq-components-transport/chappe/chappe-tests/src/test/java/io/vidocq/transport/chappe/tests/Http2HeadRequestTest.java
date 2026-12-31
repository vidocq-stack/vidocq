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

import static io.vidocq.transport.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A {@code HEAD} routed to a {@code GET} handler whose body has no known length answers with its head alone over
 * HTTP/2, as over HTTP/1.1: the producer of that body does not run, or stops at once, and the server reads none of it
 * (BUG-20261219-18). A {@code GET} on the same routes still gets the body.
 */
@Timeout(60)
class Http2HeadRequestTest {

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    private int start(Router router) {
        server = Server.builder().port(0).handler(router).build();
        server.start();
        return server.port();
    }

    /** An export whose writer would run for as long as the client takes it. */
    @Test
    void aHeadNeverRunsTheWriterOfABodyOfUnknownLength() throws Exception {
        var writers = new AtomicInteger();
        int port = start(Router.builder()
                .get("/export", _ -> Response.builder()
                        .header("Content-Type", "text/csv")
                        .body(Body.ofOutputStream(out -> {
                            writers.incrementAndGet();
                            try {
                                out.write("a,b\n".getBytes(StandardCharsets.UTF_8));
                            } catch (IOException _) {
                                // the reader is gone
                            }
                        }))
                        .build())
                .build());
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("HEAD", "/export"));
            h2.flush();
            Frame head = h2.await(TYPE_HEADERS, 1);
            assertEquals("200", head.headers().get(":status"));
            assertEquals("text/csv", head.headers().get("content-type"));
            assertTrue(head.endStream(), "the head ends the stream");

            // The same route, as a GET, runs the writer: the stream above did not.
            h2.headers(3, true, requestHeaders("GET", "/export"));
            h2.flush();
            assertEquals("a,b\n", h2.reply(3).body());
            assertEquals(1, writers.get(), "only the GET ran the writer");
        }
    }

    /** An endless producer is let go as soon as the head is written: its next write fails. */
    @Test
    void aHeadStopsTheProducerOfAnEndlessBody() throws Exception {
        var stopped = new CountDownLatch(1);
        int port = start(Router.builder()
                .get("/events", _ -> {
                    var in = new PipedInputStream(8192);
                    var out = new PipedOutputStream(in);
                    Thread.startVirtualThread(() -> {
                        try (out) {
                            byte[] event = "data: tick\n\n".getBytes(StandardCharsets.UTF_8);
                            while (true) out.write(event);
                        } catch (IOException _) {
                            stopped.countDown(); // its reader was closed
                        }
                    });
                    return Response.builder()
                            .header("Content-Type", "text/event-stream")
                            .body(Body.streaming(in))
                            .build();
                })
                .build());
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("HEAD", "/events"));
            h2.flush();
            Reply reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertEquals("", reply.body());
            assertTrue(stopped.await(30, TimeUnit.SECONDS), "the producer stopped");
        }
    }
}
