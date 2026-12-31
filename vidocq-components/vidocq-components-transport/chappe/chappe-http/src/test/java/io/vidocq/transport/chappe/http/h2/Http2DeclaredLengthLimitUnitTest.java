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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Wire.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A request whose {@code content-length} is past {@code maxRequestSize} is answered {@code 413} at once, before the
 * handler runs and before a byte of its body is read, as over HTTP/1.1; the rest of its body is refused with
 * {@code RST_STREAM(NO_ERROR)} (BUG-20261210-46). A gRPC call, which the route alone exempts from the limit, is left to
 * its route.
 */
@Timeout(60)
class Http2DeclaredLengthLimitUnitTest {

    private static final String CONTENT_LENGTH = "content-length";
    private static final long MAX = ServerConfig.DEFAULT.maxRequestSize();

    private final AtomicInteger calls = new AtomicInteger();

    private Response handle(Request request) {
        calls.incrementAndGet();
        return Response.ok();
    }

    @Test
    void aDeclaredLengthPastTheLimitIsAnswered413() {
        var frames = exchange(
                this::handle,
                1,
                headers(1, false, request("POST", "http", "localhost", CONTENT_LENGTH, "" + (MAX + 1))));

        assertEquals("413", status(frames, 1));
        assertEquals(0, calls.get(), "the handler must not run");
        Frame reset = first(frames, TYPE_RST_STREAM);
        assertNotNull(reset, "the body still on its way is refused");
        assertEquals(Http2ErrorCode.NO_ERROR.code(), reset.errorCode());
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @Test
    void aDeclaredLengthAtTheLimitIsServed() {
        var frames = exchange(
                this::handle, 1, headers(1, false, request("POST", "http", "localhost", CONTENT_LENGTH, "" + MAX)));

        assertEquals("200", status(frames, 1));
        assertEquals(1, calls.get());
    }

    @Test
    void aGrpcCallIsLeftToItsRoute() {
        var frames = exchange(
                this::handle,
                1,
                headers(
                        1,
                        false,
                        request(
                                "POST",
                                "http",
                                "localhost",
                                "content-type",
                                "application/grpc+proto",
                                CONTENT_LENGTH,
                                "" + (MAX + 1))));

        assertEquals("200", status(frames, 1));
        assertEquals(1, calls.get());
    }

    @Test
    void aMalformedRequestIsRefusedFirst() {
        var frames = exchange(
                this::handle, 1, headers(1, false, request("POST", "http", "a,b", CONTENT_LENGTH, "" + (MAX + 1))));

        assertEquals("400", status(frames, 1));
        assertEquals(0, calls.get());
    }
}
