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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The release of a response handed to chappe ends its servlet requests (BUG-20261216-03): once, whatever
 * fails on the way, only once their pipeline ended, never over HTTP/2, and never a request that kept a copy.
 */
class InputHandBackResponseTest {

    /** Chappe's request; {@link #recycle()} parses the next request of the connection into it. */
    private static final class ConnectionRequest implements Request {
        private final HttpVersion version;
        private String path = "/own";

        ConnectionRequest(HttpVersion version) {
            this.version = version;
        }

        void recycle() {
            path = "/next";
        }

        @Override public HttpMethod method() { return HttpMethod.GET; }
        @Override public URI uri() { return URI.create("http://localhost" + path); }
        @Override public String path() { return path; }
        @Override public String query() { return null; }
        @Override public HttpVersion version() { return version; }
        @Override public Headers headers() { return Headers.empty(); }
        @Override public Body body() { return Body.empty(); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
    }

    /** A body whose release counts, and throws when asked to. */
    private static final class CountingBody implements Body {
        private final Body bytes = Body.of("abc");
        private final boolean failing;
        final AtomicInteger releases = new AtomicInteger();

        CountingBody(boolean failing) {
            this.failing = failing;
        }

        @Override public long contentLength() { return bytes.contentLength(); }
        @Override public InputStream asInputStream() { return bytes.asInputStream(); }
        @Override public Flow.Publisher<ByteBuffer> asPublisher() { return bytes.asPublisher(); }

        @Override
        public void release() {
            releases.incrementAndGet();
            if (failing) throw new IllegalStateException("the release failed");
        }
    }

    private static HttpServletRequestImpl request(ConnectionRequest chappe) {
        var req = new HttpServletRequestImpl(chappe, new VidocqServletContext("/"), "", "/own", null);
        req.bindResponse(new HttpServletResponseImpl());
        return req;
    }

    private static Response response(Body body) {
        return Response.builder().status(StatusCode.OK).header("X-Test", "yes").body(body).build();
    }

    @Test
    void theReleaseEndsTheRequestsOnceEvenWhenTheHookAndTheBodyFail() {
        var chappe = new ConnectionRequest(HttpVersion.HTTP_1_1);
        var req = request(chappe);
        var body = new CountingBody(true);
        var before = new AtomicInteger();
        Runnable failingHook = () -> {
            before.incrementAndGet();
            throw new IllegalStateException("the hook failed");
        };
        var ended = CompletableFuture.<Void>completedFuture(null);
        var response = new InputHandBackResponse(response(body), failingHook, List.of(req), ended);

        assertDoesNotThrow(response::release);
        assertDoesNotThrow(response::release);
        chappe.recycle();

        assertEquals(1, before.get());
        assertEquals(1, body.releases.get());
        assertThrows(IllegalStateException.class, req::getRequestURI);
    }

    @Test
    void aPipelineThatStillRunsKeepsItsRequest() {
        var chappe = new ConnectionRequest(HttpVersion.HTTP_1_1);
        var req = request(chappe);
        var requests = new ArrayList<>(List.of(req));
        var running = new CompletableFuture<Void>();

        Runnable nothing = () -> { /* the pipeline is not awaited here */ };
        new InputHandBackResponse(response(Body.empty()), nothing, requests, running).release();

        assertEquals("/own", req.getRequestURI());
    }

    @Test
    void anHttp2RequestIsNeverEnded() {
        var chappe = new ConnectionRequest(HttpVersion.HTTP_2);
        var req = request(chappe);

        new InputHandBackResponse(response(Body.empty()), List.of(req)).release();

        assertEquals("/own", req.getRequestURI());
    }

    @Test
    void anAsyncRequestKeepsTheCopyItTook() {
        var chappe = new ConnectionRequest(HttpVersion.HTTP_1_1);
        var req = request(chappe);
        req.startAsync();
        req.keepOwnCopy();

        new InputHandBackResponse(response(Body.empty()), List.of(req)).release();
        chappe.recycle();

        assertEquals("/own", req.getRequestURI());
    }

    @Test
    void everythingButTheReleaseIsTheDelegates() throws IOException {
        var delegate = response(Body.of("abc"));
        var response = new InputHandBackResponse(delegate, List.of());

        assertSame(response, response.body());
        assertEquals(StatusCode.OK, response.status());
        assertEquals("yes", response.headers().firstOrNull("X-Test"));
        assertEquals(delegate.trailers(), response.trailers());
        assertEquals(3, response.contentLength());
        try (var in = response.asInputStream()) {
            assertEquals("abc", new String(in.readAllBytes(), StandardCharsets.US_ASCII));
        }
        assertNotNull(response.asPublisher());
    }

    @Test
    void aResponseWithoutBodyReleasesAnEmptyOne() {
        Response bodiless = new Response() {
            @Override public StatusCode status() { return StatusCode.NO_CONTENT; }
            @Override public Headers headers() { return Headers.empty(); }
            @Override public Body body() { return null; }
        };
        var response = new InputHandBackResponse(bodiless, List.of());

        assertEquals(0, response.contentLength());
        assertDoesNotThrow(response::release);
    }
}
