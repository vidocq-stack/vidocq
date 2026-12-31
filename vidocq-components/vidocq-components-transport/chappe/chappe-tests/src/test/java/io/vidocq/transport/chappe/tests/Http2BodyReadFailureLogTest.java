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

import static io.vidocq.transport.chappe.tests.H2TestConnection.PROTOCOL_ERROR;
import static io.vidocq.transport.chappe.tests.H2TestConnection.TYPE_RST_STREAM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An HTTP/2 request body whose read fails for the client (here a body shorter than its {@code content-length}, which
 * resets the stream) is logged at {@code DEBUG}, in one line without a stack trace nor a value of the request, when
 * that failure escapes the handler. It was a {@code WARNING} with its stack trace, once per request, on demand
 * (BUG-20261210-47).
 */
@Timeout(60)
class Http2BodyReadFailureLogTest {

    private static final String PATH = "/h2/body-read-failure";
    private static final String LOGGER = "io.vidocq.transport.chappe.http.h2.Http2Connection";
    private static final int STREAM = 0x2F1;

    private final CountDownLatch reading = new CountDownLatch(1);
    private Server server;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .post(PATH, req -> {
                    reading.countDown();
                    try {
                        return Response.ok(req.body().asInputStream().readAllBytes().length + "");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void aBodyReadTheClientFailedIsLoggedAtDebug() throws Exception {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(STREAM, false, H2TestConnection.requestHeaders("POST", PATH, "content-length", "5"));
            h2.flush();
            assertTrue(reading.await(10, TimeUnit.SECONDS), "the handler reads the body");
            h2.data(STREAM, true, "abc".getBytes(StandardCharsets.US_ASCII));
            h2.flush();

            assertEquals(PROTOCOL_ERROR, h2.await(TYPE_RST_STREAM, STREAM).errorCode());
        }

        var debug = awaitDebugLine();
        assertNull(debug.thrown(), "no stack trace");
        assertFalse(debug.message().contains(PATH), "no value of the request: " + debug.message());
        assertTrue(
                records(System.Logger.Level.WARNING).stream()
                        .noneMatch(r -> r.message().contains(PATH)),
                () -> "no WARNING: " + records(System.Logger.Level.WARNING));
    }

    /** The DEBUG line of the failed read on {@link #STREAM}, once the handler has ended (10 s at most). */
    private static CapturingLoggerFinder.Entry awaitDebugLine() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (var r : records(System.Logger.Level.DEBUG)) {
                if (r.message().contains("stream " + STREAM + " ")) return r;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        throw new AssertionError("no DEBUG line for stream " + STREAM + ": " + records(System.Logger.Level.DEBUG));
    }

    private static List<CapturingLoggerFinder.Entry> records(System.Logger.Level level) {
        return CapturingLoggerFinder.RECORDS.stream()
                .filter(r -> LOGGER.equals(r.logger()) && r.level() == level && r.message() != null)
                .toList();
    }
}
