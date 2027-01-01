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
package io.vidocq.jakartaee.cassini.jdkhttp;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStreamingSink;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stream whose headers cannot be sent, the client being gone, gives a sink that is closed from the start, as the
 * servlet transport's does: a send fails at once, and a broadcaster or a loop on {@code isClosed()} drops it. No sink
 * made Cassini hold every event in memory until the application closed it, which nothing told it to do.
 */
class JdkHttpStreamingTest {

    /** An exchange whose client left: the response headers cannot be sent. */
    private static final class GoneClient extends HttpExchange {
        private final Headers requestHeaders = new Headers();
        private final Headers responseHeaders = new Headers();

        @Override public Headers getRequestHeaders() { return requestHeaders; }
        @Override public Headers getResponseHeaders() { return responseHeaders; }
        @Override public URI getRequestURI() { return URI.create("/events"); }
        @Override public String getRequestMethod() { return "GET"; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { /* nothing is open */ }
        @Override public InputStream getRequestBody() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream getResponseBody() { return OutputStream.nullOutputStream(); }
        @Override public void sendResponseHeaders(int rCode, long responseLength) throws IOException {
            throw new IOException("Broken pipe");
        }
        @Override public InetSocketAddress getRemoteAddress() { return InetSocketAddress.createUnresolved("127.0.0.1", 4711); }
        @Override public int getResponseCode() { return -1; }
        @Override public InetSocketAddress getLocalAddress() { return InetSocketAddress.createUnresolved("127.0.0.1", 8080); }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { /* none kept */ }
        @Override public void setStreams(InputStream i, OutputStream o) { /* none kept */ }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }

    @Test
    void aStreamThatCannotStartIsClosed() {
        JdkHttpExchange exchange = new JdkHttpExchange(new GoneClient());

        CassiniStreamingSink sink = exchange.openForStreaming(200, Map.of("Content-Type", List.of("text/event-stream")));

        assertNotNull(sink, "no sink would make the caller keep every event until the application closes it");
        assertFalse(sink.isOpen());
        assertTrue(sink.writeChunk("data: 1\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toCompletableFuture().isCompletedExceptionally());
    }

    @Test
    void aSinkThatCouldNotStartFailsAFlushAndClosesWithoutError() throws Exception {
        JdkHttpExchange exchange = new JdkHttpExchange(new GoneClient());
        CassiniStreamingSink sink = exchange.openForStreaming(200, Map.of("Content-Type", List.of("text/event-stream")));

        assertTrue(sink.flush().toCompletableFuture().isCompletedExceptionally());
        sink.close().toCompletableFuture().get();
        assertFalse(sink.isOpen());
    }
}
