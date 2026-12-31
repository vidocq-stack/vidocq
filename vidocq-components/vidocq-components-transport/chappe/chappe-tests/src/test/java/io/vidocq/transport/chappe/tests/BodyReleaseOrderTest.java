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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The contract of {@link Body#release()} over HTTP/1.1: the release runs on the connection's thread, after the
 * response and its trailers were written, or their write failed, and before the server reuses the request object of
 * the connection for the next request. Until the release returns, the request the handler was given still holds its
 * method, path and headers, and the next request is neither parsed nor handled. A host that ends its own request
 * from the release (Foy ends the servlet request
 * there) depends on it, on every exit (BUG-20261216-16).
 */
@Timeout(30)
class BodyReleaseOrderTest {

    private static final String NEXT = "GET /next HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n";

    private static final String ON_CONNECTION_THREAD = " on the connection thread";

    /** What happened, in order: a handler ran, trailers were asked for, a body was released (with what it saw). */
    private final List<String> events = new CopyOnWriteArrayList<>();

    private Server server;

    @BeforeEach
    void setUp() {
        server = Server.builder().port(0).handler(this::handle).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void aResponseWrittenWholeIsReleasedAfterItsTrailersAndBeforeTheNextRequest() throws IOException {
        exchange("GET /chunked HTTP/1.1\r\nHost: x\r\nX-Probe: chunked\r\n\r\n" + NEXT);

        assertEquals(
                List.of(
                        "handle GET /chunked",
                        "trailers",
                        "release GET /chunked chunked" + ON_CONNECTION_THREAD,
                        "handle GET /next"),
                events);
    }

    @Test
    void aHeadIsReleasedBeforeTheNextRequest() throws IOException {
        exchange("HEAD /chunked HTTP/1.1\r\nHost: x\r\nX-Probe: head\r\n\r\n" + NEXT);

        assertReleasedBeforeTheNextRequest("release HEAD /chunked head" + ON_CONNECTION_THREAD);
    }

    @Test
    void aNoContentIsReleasedBeforeTheNextRequest() throws IOException {
        exchange("GET /204 HTTP/1.1\r\nHost: x\r\nX-Probe: 204\r\n\r\n" + NEXT);

        assertReleasedBeforeTheNextRequest("release GET /204 204" + ON_CONNECTION_THREAD);
    }

    @Test
    void aNotModifiedIsReleasedBeforeTheNextRequest() throws IOException {
        exchange("GET /304 HTTP/1.1\r\nHost: x\r\nX-Probe: 304\r\n\r\n" + NEXT);

        assertReleasedBeforeTheNextRequest("release GET /304 304" + ON_CONNECTION_THREAD);
    }

    @Test
    void aResponseWhoseWriteFailedIsReleasedWithItsRequestIntact() throws IOException {
        exchange("GET /failing HTTP/1.1\r\nHost: x\r\nX-Probe: failing\r\n\r\n" + NEXT);

        awaitRelease();
        assertEquals(
                "release GET /failing failing" + ON_CONNECTION_THREAD,
                releases().getFirst());
        assertFalse(events.contains("handle GET /next"), "the connection closes after a failed write: " + events);
    }

    @Test
    void theResponseToAMalformedBodyIsReleasedWithItsRequestIntact() throws IOException {
        exchange("POST /unreadable HTTP/1.1\r\nHost: x\r\nX-Probe: malformed\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "zz\r\n\r\n" + NEXT);

        awaitRelease();
        assertEquals(
                "release POST /unreadable malformed" + ON_CONNECTION_THREAD,
                releases().getFirst());
        assertFalse(events.contains("handle GET /next"), "the connection closes after a failed body read: " + events);
    }

    @Test
    void theResponseToABodyTooLargeIsReleasedWithItsRequestIntact() throws IOException {
        server.stop();
        server = Server.builder()
                .port(0)
                .maxRequestSize(16)
                .handler(this::handle)
                .build();
        server.start();

        exchange("POST /unreadable HTTP/1.1\r\nHost: x\r\nX-Probe: too-large\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "40\r\n" + "a".repeat(64) + "\r\n0\r\n\r\n" + NEXT);

        awaitRelease();
        assertEquals(
                "release POST /unreadable too-large" + ON_CONNECTION_THREAD,
                releases().getFirst());
        assertFalse(events.contains("handle GET /next"), "the connection closes after a body too large: " + events);
    }

    private Response handle(Request req) {
        String path = req.path();
        events.add("handle " + req.method() + " " + path);
        return switch (path) {
            case "/next" -> Response.ok("NEXT");
            case "/204" -> new Observed(StatusCode.NO_CONTENT, recorded(req, stream("x")));
            case "/304" -> new Observed(StatusCode.NOT_MODIFIED, recorded(req, stream("x")));
            case "/failing" -> new Observed(StatusCode.OK, recorded(req, new FailingStream()));
            case "/unreadable" -> {
                try (var in = req.body().asInputStream()) {
                    in.readAllBytes();
                    yield Response.ok("read");
                } catch (IOException _) {
                    yield new Observed(StatusCode.BAD_REQUEST, recorded(req, stream("unreadable")));
                }
            }
            default -> new Observed(StatusCode.OK, recorded(req, stream("CHUNKED")));
        };
    }

    /** A response whose call for its trailers is recorded. */
    private final class Observed implements Response {
        private final StatusCode status;
        private final Body body;

        Observed(StatusCode status, Body body) {
            this.status = status;
            this.body = body;
        }

        @Override
        public StatusCode status() {
            return status;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Body body() {
            return body;
        }

        @Override
        public Headers trailers() {
            events.add("trailers");
            return Headers.empty();
        }
    }

    /**
     * A body of unknown length read from {@code in}, whose release records what {@code req} holds by then, and whether
     * it runs on the thread of the handler: over HTTP/1.1, the connection's.
     */
    private Body recorded(Request req, InputStream in) {
        Thread connectionThread = Thread.currentThread();
        return new Body() {
            @Override
            public long contentLength() {
                return -1;
            }

            @Override
            public InputStream asInputStream() {
                return in;
            }

            @Override
            public Flow.Publisher<ByteBuffer> asPublisher() {
                throw new UnsupportedOperationException("read as a stream over HTTP/1.1");
            }

            @Override
            public void release() {
                events.add("release " + req.method() + " " + req.path() + " "
                        + req.headers().firstOrNull("X-Probe")
                        + (Thread.currentThread().equals(connectionThread)
                                ? ON_CONNECTION_THREAD
                                : " on another thread"));
            }
        };
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.US_ASCII));
    }

    /** A stream that fails at its first read, once the response head is out. */
    private static final class FailingStream extends InputStream {
        @Override
        public int read() throws IOException {
            throw new IOException("the producer failed on purpose");
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            throw new IOException("the producer failed on purpose");
        }
    }

    /** Sends {@code requests} on one connection and reads up to its end. */
    private void exchange(String requests) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(requests.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.getInputStream().readAllBytes();
        } catch (SocketException _) {
            // A connection the server closed on a failure may be reset under the client's read.
        }
    }

    private void assertReleasedBeforeTheNextRequest(String release) {
        int released = events.indexOf(release);
        int next = events.indexOf("handle GET /next");
        assertTrue(released >= 0, "released with its request intact: " + events);
        assertTrue(next > released, "the next request after the release: " + events);
        assertEquals(1, releases().size(), "released once: " + events);
    }

    private List<String> releases() {
        return events.stream().filter(e -> e.startsWith("release ")).toList();
    }

    /** The release of a connection that closes may come after the client read the end of the connection. */
    private void awaitRelease() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (releases().isEmpty() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        assertFalse(releases().isEmpty(), "never released: " + events);
    }
}
