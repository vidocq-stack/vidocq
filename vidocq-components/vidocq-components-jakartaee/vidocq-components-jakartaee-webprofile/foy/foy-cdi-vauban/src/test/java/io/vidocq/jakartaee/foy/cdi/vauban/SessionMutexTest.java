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
package io.vidocq.jakartaee.foy.cdi.vauban;

import io.vidocq.jakartaee.foy.cdi.vauban.TestApps.Deployed;
import io.vidocq.jakartaee.foy.cdi.vauban.TestApps.ProcessorPath;
import io.vidocq.jakartaee.foy.cdi.vauban.TestApps.Result;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static io.vidocq.jakartaee.foy.cdi.vauban.TestApps.boot;
import static io.vidocq.jakartaee.foy.cdi.vauban.TestApps.deploy;
import static io.vidocq.jakartaee.foy.cdi.vauban.TestApps.withTccl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vauban creates a session-scoped bean under the lock its {@code SessionStore} names, so that two concurrent requests
 * of one session create it once. That lock must be the session's own, not the session object the application holds
 * and the container uses for its access tracking: a bean that takes a long time to create must not stall the other
 * requests of the session.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("A slow session-scoped bean stalls no other request of its session")
class SessionMutexTest {

    private static final String CONTEXT_PATH = "/app";
    private static final String ENTERED = "foy.test.slow.entered";
    private static final String RELEASE = "foy.test.slow.release";
    private static final String CREATED = "foy.test.slow.created";
    private static final String ARRIVED = "foy.test.slow.arrived";

    /** Its creation waits for the test: it signals that it began, then waits to be released. */
    private static final String SLOW_BEAN = """
            package mutex.app;

            import jakarta.annotation.PostConstruct;
            import java.util.concurrent.CountDownLatch;
            import java.util.concurrent.atomic.AtomicInteger;

            @jakarta.enterprise.context.SessionScoped
            public class Slow {
                private final String id = java.util.UUID.randomUUID().toString();

                @PostConstruct
                void init() {
                    ((AtomicInteger) System.getProperties().get("foy.test.slow.created")).incrementAndGet();
                    ((CountDownLatch) System.getProperties().get("foy.test.slow.entered")).countDown();
                    try {
                        ((CountDownLatch) System.getProperties().get("foy.test.slow.release")).await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                public String id() {
                    return id;
                }
            }
            """;

    private static final String SERVLET = """
            package mutex.app;

            import jakarta.inject.Inject;
            import jakarta.servlet.http.HttpServlet;
            import jakarta.servlet.http.HttpServletRequest;
            import jakarta.servlet.http.HttpServletResponse;
            import java.util.concurrent.atomic.AtomicInteger;

            @jakarta.servlet.annotation.WebServlet({"/init", "/slow", "/plain"})
            public class Servlet extends HttpServlet {
                @Inject Slow slow;

                @Override
                protected void doGet(HttpServletRequest q, HttpServletResponse r) throws java.io.IOException {
                    switch (q.getServletPath()) {
                        case "/slow" -> {
                            ((AtomicInteger) System.getProperties().get("foy.test.slow.arrived")).incrementAndGet();
                            r.getWriter().write(slow.id());
                        }
                        case "/plain" -> r.getWriter().write(String.valueOf(q.getSession(false) != null));
                        default -> r.getWriter().write(q.getSession().getId());
                    }
                }
            }
            """;

    private Result app;
    private final HttpClient client = HttpClient.newHttpClient();
    private CountDownLatch entered;
    private CountDownLatch release;
    private AtomicInteger created;
    private AtomicInteger arrived;

    @BeforeAll
    void compileTheApplication(@TempDir Path tempDir) throws Exception {
        app = TestApps.compile(tempDir, ProcessorPath.CLASS_PATH, List.of(), SLOW_BEAN, SERVLET);
        assertTrue(app.success(), app::messages);
    }

    @AfterAll
    void closeTheClient() {
        client.close();
    }

    @BeforeEach
    void installTheGates() {
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
        created = new AtomicInteger();
        arrived = new AtomicInteger();
        System.getProperties().put(ARRIVED, arrived);
        System.getProperties().put(ENTERED, entered);
        System.getProperties().put(RELEASE, release);
        System.getProperties().put(CREATED, created);
    }

    @AfterEach
    void removeTheGates() {
        release.countDown();
        System.getProperties().remove(ENTERED);
        System.getProperties().remove(RELEASE);
        System.getProperties().remove(CREATED);
        System.getProperties().remove(ARRIVED);
    }

    @Test
    @DisplayName("while a bean is created, the other requests of the session run, and the bean is still created once")
    void aSlowCreationStallsNoOtherRequestOfTheSession() throws Exception {
        // Closed first: a creation that still waits must be let go before the application is undeployed.
        AutoCloseable letGo = release::countDown;
        try (var server = new Server(); var _ = letGo) {
            String cookie = cookieOf(client.send(server.request(null, "/init"), HttpResponse.BodyHandlers.ofString()));

            var first = client.sendAsync(server.request(cookie, "/slow"), HttpResponse.BodyHandlers.ofString());
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the first request began to create the bean");

            var other = client.sendAsync(server.request(cookie, "/plain"), HttpResponse.BodyHandlers.ofString());
            var answered = other.get(10, TimeUnit.SECONDS);
            assertEquals(200, answered.statusCode(), "a request of the session that needs no bean answers");
            assertEquals("true", answered.body());

            // A second first use of the same bean waits for the creation under way instead of making another.
            var second = client.sendAsync(server.request(cookie, "/slow"), HttpResponse.BodyHandlers.ofString());
            awaitArrivals(2);
            release.countDown();

            var firstBody = first.get(10, TimeUnit.SECONDS).body();
            var secondBody = second.get(10, TimeUnit.SECONDS).body();
            assertEquals(firstBody, secondBody, "both requests got the one instance");
            assertEquals(1, created.get(), "the bean was created once");
        }
    }

    /** Waits until {@code expected} requests reached the servlet that uses the bean. */
    private void awaitArrivals(int expected) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (arrived.get() < expected) {
            assertTrue(System.nanoTime() < deadline, "the second request never reached the servlet");
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
    }

    private static String cookieOf(HttpResponse<String> response) {
        var header = response.headers().firstValue("set-cookie");
        assertTrue(header.isPresent(), "the first request started a session");
        return header.get().substring(0, header.get().indexOf(';'));
    }

    /** The application deployed at {@link #CONTEXT_PATH}, served on a free port. */
    private final class Server implements AutoCloseable {
        private final URLClassLoader loader;
        private final VaubanContainer container;
        private final Deployed deployed;

        Server() throws Exception {
            loader = app.loader();
            container = withTccl(loader, () -> boot(loader));
            deployed = deploy(container, loader, CONTEXT_PATH);
        }

        HttpRequest request(String cookie, String path) {
            var request = HttpRequest.newBuilder(deployed.uri(CONTEXT_PATH + path)).timeout(Duration.ofSeconds(30));
            if (cookie != null) request.header("Cookie", cookie);
            return request.build();
        }

        @Override
        public void close() throws Exception {
            try (loader; container; deployed) {
                // Closes the deployment, then the container, then the loader.
            }
        }
    }
}
