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
package io.vidocq.chappe.tests;

import static io.vidocq.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The fields of an HTTP/2 request that RFC 9113 §8.2.1 and §8.3.1 make malformed are answered {@code 400} on their
 * stream alone, before the handler runs; the connection and its other streams go on.
 */
@Timeout(60)
class Http2RequestFieldsTest {

    private Server server;
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void start() {
        server = Server.builder()
                .port(0)
                .handler(request -> {
                    calls.incrementAndGet();
                    return Response.ok(request.header("host").orElse("-"));
                })
                .build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /**
     * A field of an empty name, which HPACK can carry, is malformed (RFC 9113 §8.2.1). It used to fail the frame loop
     * with a {@code StringIndexOutOfBoundsException}: a {@code WARNING} with its stack trace and
     * {@code GOAWAY(INTERNAL_ERROR)}, every stream of the connection lost (BUG-20261209-115).
     */
    @Test
    void aFieldOfAnEmptyNameIsRefusedOnItsStreamAlone() throws IOException {
        assertRefusedThenServed(requestHeaders("GET", "/", "", "value"));
    }

    /** Sends {@code block} on stream 1, expects {@code 400}, then a valid GET on stream 3 served. */
    private void assertRefusedThenServed(byte[] block) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block);
            h2.flush();
            assertEquals("400", h2.reply(1).status());
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("200", h2.reply(3).status());
        }
        assertEquals(1, calls.get(), "only the valid request reaches the handler");
    }
}
