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
package io.vidocq.jakartaee.foy.internal;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.bridge.ChappeServletBridge;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.dispatcher.FilterRegistry;
import io.vidocq.jakartaee.foy.internal.dispatcher.ServletDispatcher;
import io.vidocq.jakartaee.foy.internal.dispatcher.UrlPatternMatcher;
import io.vidocq.jakartaee.foy.internal.session.InMemorySessionStore;
import io.vidocq.jakartaee.foy.internal.session.SessionManager;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread the application starts without an async cycle, and that outlives {@code service()}, never reads
 * the next request of an HTTP/1.1 connection through the request it kept: once the response was completed
 * (its trailers included), the request reads as ended. Servlet 6.1 section 3.13 leaves the use of a request
 * outside {@code service()} undefined; an async request keeps reading its own (BUG-20261205-87,
 * BUG-20261216-03).
 */
@Timeout(60)
class StrayThreadAfterTheExchangeEndToEndTest {

    private static final long BOUND_MILLIS = 10_000;
    /** How long the servlet of a failed commit waits for what must not happen while it still runs. */
    private static final long WINDOW_MILLIS = 500;
    private static final String ENDED = "ended";
    private static final String FIRST_BODY = "first-body";
    private static final String SECOND_BODY = "second-body";
    private static final String ERROR_PAGE = "Internal Server Error";
    private static final String SECOND_REQUEST =
            "GET /second?who=bob HTTP/1.1\r\nHost: localhost\r\nX-User: bob\r\nCookie: id=bob\r\n\r\n";

    private Server server;

    /** Counted down when the second request of the connection reaches its servlet. */
    private final CountDownLatch secondInService = new CountDownLatch(1);
    /** Counted down once the thread of the first request read it. */
    private final CountDownLatch strayDone = new CountDownLatch(1);
    /** What the thread of the first request read, while the second one was in service. */
    private final CompletableFuture<String> seen = new CompletableFuture<>();
    /** What the servlet of a failed commit read of its own request while it still ran. */
    private final CompletableFuture<String> own = new CompletableFuture<>();

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /**
     * The first request starts a thread that waits for the second one to be in service, then reads the
     * request it kept: it never reads the second request's method, path, header, parameter or cookie.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "buffered, " + ENDED,
            "committed, " + ENDED,
            "nocontent, " + ENDED,
            "trailer, " + ENDED,
            "failed, " + ENDED,
            "error, " + ENDED,
            "forward, " + ENDED,
            "include, " + ENDED,
            "async, GET /first alice alice alice"
    })
    void aThreadThatOutlivesItsRequestNeverReadsTheNextOne(String variant, String expected) throws Exception {
        int port = start();
        try (var raw = new RawClient(port)) {
            raw.send(firstRequest(variant, ""));
            raw.readHead();
            String end = endOfFirst(variant);
            if (end != null) raw.readUntil(end);
            raw.send(SECOND_REQUEST);
            raw.readUntil(SECOND_BODY);
            assertEquals(expected, seen.get(20, TimeUnit.SECONDS));
        }
    }

    /** Same, with the second request sent in the same write as the first. */
    @Test
    void aPipelinedRequestIsNeverReadThroughThePreviousOne() throws Exception {
        int port = start();
        try (var raw = new RawClient(port)) {
            raw.send(firstRequest("buffered", "") + SECOND_REQUEST);
            raw.readUntil(SECOND_BODY);
            assertEquals(ENDED, seen.get(20, TimeUnit.SECONDS));
        }
    }

    /** A connection that closes after the response: the request reads as ended all the same. */
    @Test
    void aRequestOnAClosingConnectionEndsWithItsResponse() throws Exception {
        int port = start();
        try (var raw = new RawClient(port)) {
            raw.send(firstRequest("buffered", "Connection: close\r\n"));
            raw.readAll();
            assertTrue(raw.received().contains(FIRST_BODY), raw.received());
            secondInService.countDown(); // no second request on this connection: the thread reads now
            assertEquals(ENDED, seen.get(20, TimeUnit.SECONDS));
        }
    }

    /**
     * A head that cannot be built (here a cookie whose value the cookie rules refuse) is answered with a 500,
     * and the connection reads no next request until the pipeline ended: the servlet that still runs keeps
     * reading its own request, the thread it started reads an ended one, and the second request is served on
     * the same connection afterwards.
     */
    @Test
    void aFailedCommitHoldsTheNextRequestUntilThePipelineEnded() throws Exception {
        int port = start();
        try (var raw = new RawClient(port)) {
            raw.send(firstRequest("commitfail", ""));
            assertTrue(raw.readHead().startsWith("HTTP/1.1 500"));
            raw.readUntil(ERROR_PAGE);
            raw.send(SECOND_REQUEST);
            raw.readUntil(SECOND_BODY);
            assertEquals("during=false alice", own.get(20, TimeUnit.SECONDS));
            assertEquals(ENDED, seen.get(20, TimeUnit.SECONDS));
        }
    }

    private static String firstRequest(String variant, String extraHeaders) {
        return "GET /first?who=alice&variant=" + variant + " HTTP/1.1\r\nHost: localhost\r\n"
                + "X-User: alice\r\nCookie: id=alice\r\n" + extraHeaders + "\r\n";
    }

    /**
     * What ends the first response on the wire: its trailer, which its supplier read from its own request,
     * or the container's error page, or its body; {@code null} when its head does.
     */
    private static String endOfFirst(String variant) {
        return switch (variant) {
            case "trailer" -> "seen-by-trailer: alice";
            case "failed", "error" -> ERROR_PAGE;
            case "nocontent" -> null;
            default -> FIRST_BODY;
        };
    }

    // ---- the application ----

    private int start() {
        HttpServlet first = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp)
                    throws IOException, ServletException {
                String variant = req.getParameter("variant");
                switch (variant) {
                    case "async" -> {
                        startAsyncReader(req);
                        resp.getWriter().write(FIRST_BODY);
                    }
                    case "forward" -> req.getRequestDispatcher("/target").forward(req, resp);
                    case "include" -> req.getRequestDispatcher("/target").include(req, resp);
                    case "commitfail" -> failCommit(req, resp);
                    default -> {
                        Thread.ofVirtual().start(() -> readLater(req));
                        answer(variant, req, resp);
                    }
                }
            }
        };
        // The target of a dispatch: its thread keeps the dispatched view of the request.
        HttpServlet target = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                Thread.ofVirtual().start(() -> readLater(req));
                resp.getWriter().write(FIRST_BODY);
            }
        };
        HttpServlet second = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                secondInService.countDown();
                try {
                    assertTrue(strayDone.await(BOUND_MILLIS, TimeUnit.MILLISECONDS));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                resp.setContentType("text/plain");
                resp.getWriter().write(SECOND_BODY);
            }
        };
        var mappings = List.of(
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/first"), first, "first", true),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/target"), target, "target"),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/second"), second, "second"));
        var context = new VidocqServletContext("/");
        var sessions = new SessionManager(new InMemorySessionStore(), context, 1800);
        var bridge = new ChappeServletBridge(new ServletDispatcher(mappings),
                new FilterRegistry(List.of()), TestSecurity.permitAll(context), sessions, "/");
        var r = TestServerLauncher.start(bridge);
        server = r.server;
        return r.port;
    }

    /** The response of the first request, for {@code variant}. */
    private static void answer(String variant, HttpServletRequest req, HttpServletResponse resp)
            throws IOException, ServletException {
        resp.setContentType("text/plain");
        switch (variant) {
            case "committed" -> resp.flushBuffer();
            case "nocontent" -> {
                resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                resp.flushBuffer();
                return;
            }
            case "trailer" -> resp.setTrailerFields(() -> Map.of("seen-by-trailer", req.getHeader("X-User")));
            case "failed" -> throw new ServletException("first-failure");
            case "error" -> throw new AssertionError("first-error");
            default -> { /* buffered */ }
        }
        resp.getWriter().write(FIRST_BODY);
    }

    /** An async request: its own thread completes the cycle, then reads it later. */
    private void startAsyncReader(HttpServletRequest req) {
        var async = req.startAsync();
        Thread.ofVirtual().start(() -> {
            async.complete();
            readLater(req);
        });
    }

    /**
     * A cookie changed, once added, to a value its {@code Set-Cookie} line cannot carry: the commit fails. The
     * servlet then waits for the second request, which must not come while it runs, and reads its own request.
     */
    private void failCommit(HttpServletRequest req, HttpServletResponse resp) {
        Thread.ofVirtual().start(() -> readLater(req));
        Cookie late = new Cookie("late", "valid");
        resp.addCookie(late);
        late.setValue("a;b");
        try {
            resp.flushBuffer();
            own.complete("the commit did not fail");
        } catch (IOException _) {
            try {
                boolean during = secondInService.await(WINDOW_MILLIS, TimeUnit.MILLISECONDS);
                own.complete("during=" + during + " " + req.getHeader("X-User"));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                own.complete("interrupted");
            }
        }
    }

    /** Waits for the second request to be in service, then reads {@code req}. */
    private void readLater(HttpServletRequest req) {
        try {
            if (!secondInService.await(BOUND_MILLIS, TimeUnit.MILLISECONDS)) {
                seen.complete("the second request never came");
                return;
            }
            seen.complete(read(req));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            seen.complete("interrupted");
        } catch (RuntimeException e) {
            seen.complete("failed: " + e);
        } finally {
            strayDone.countDown();
        }
    }

    /** What {@code req} reads, or {@link #ENDED} when its reads fail as those of an ended request. */
    private static String read(HttpServletRequest req) {
        try {
            return req.getMethod() + " " + req.getRequestURI() + " " + req.getHeader("X-User") + " "
                    + req.getParameter("who") + " " + cookie(req);
        } catch (IllegalStateException _) {
            return ENDED;
        }
    }

    private static String cookie(HttpServletRequest req) {
        Cookie[] cookies = req.getCookies();
        return cookies == null || cookies.length == 0 ? null : cookies[0].getValue();
    }
}
