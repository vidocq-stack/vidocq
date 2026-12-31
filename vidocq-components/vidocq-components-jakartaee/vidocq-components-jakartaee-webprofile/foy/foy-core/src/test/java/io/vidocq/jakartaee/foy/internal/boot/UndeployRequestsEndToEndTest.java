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
package io.vidocq.jakartaee.foy.internal.boot;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.LogCapture;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The requests around an undeploy (Servlet 6.1 section 2.3.4). The documented order closes the deployment
 * before the server stops, so requests still arrive while the application goes away: from the moment the
 * undeploy starts, a new request gets 503 and never reaches a filter or a servlet (BUG-20261115-02), and
 * the requests already in service may finish, for a bounded time, before {@code destroy()}
 * (BUG-20261115-03).
 */
@Timeout(30)
class UndeployRequestsEndToEndTest {

    private static final String PATH = "/probe";
    private static final String SERVICE = "service";
    private static final String DESTROY = "destroy";

    /** What the servlet of one test records, and where it can be held. */
    static final class Probe {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch serviceEntered = new CountDownLatch(1);
        final CountDownLatch serviceGate = new CountDownLatch(1);
        final CountDownLatch destroyEntered = new CountDownLatch(1);
        final CountDownLatch destroyGate = new CountDownLatch(1);
        volatile boolean holdService;
        volatile boolean holdDestroy;
    }

    /** Records its requests and its {@code destroy()}; either can be held on a gate of the probe. */
    public static final class ProbeServlet extends HttpServlet {
        private final transient Probe probe;

        ProbeServlet(Probe probe) {
            this.probe = probe;
        }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            probe.events.add(SERVICE);
            if (probe.holdService) {
                probe.serviceEntered.countDown();
                await(probe.serviceGate);
                probe.events.add("service end");
            }
            resp.getWriter().write("served");
        }

        @Override
        public void destroy() {
            probe.events.add(DESTROY);
            if (probe.holdDestroy) {
                probe.destroyEntered.countDown();
                await(probe.destroyGate);
            }
        }

        private static void await(CountDownLatch gate) {
            try {
                if (!gate.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("the gate never opened");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private final Probe probe = new Probe();
    /** Holds the close of an upgraded connection a test registers. */
    private final CountDownLatch stuckConnection = new CountDownLatch(1);
    private final HttpClient client = HttpClient.newHttpClient();
    private Deployment deployment;
    private Server server;
    private int port;

    @AfterEach
    void tearDown() {
        probe.serviceGate.countDown();
        probe.destroyGate.countDown();
        stuckConnection.countDown();
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
        client.close();
    }

    /** Once the undeploy is over and before the server stops, a request gets 503 and the servlet never sees it. */
    @Test
    void aRequestAfterTheUndeployGets503() throws Exception {
        deploy();
        assertEquals(200, get().statusCode());
        deployment.close();
        assertRefusedUntilTheUndeploysBound(get());
        assertEquals(List.of(SERVICE, DESTROY), probe.events, "the servlet served a request after its undeploy");
    }

    /** From the moment the undeploy starts: a request while the servlet's {@code destroy()} runs gets 503. */
    @Test
    void aRequestWhileTheUndeployRunsGets503() throws Exception {
        probe.holdDestroy = true;
        deploy();
        Thread undeploy = Thread.ofVirtual().start(deployment::close);
        assertTrue(probe.destroyEntered.await(5, TimeUnit.SECONDS), DESTROY);
        try {
            assertRefusedUntilTheUndeploysBound(get());
            assertEquals(List.of(DESTROY), probe.events, "the servlet served a request during its undeploy");
        } finally {
            probe.destroyGate.countDown();
        }
        assertTrue(undeploy.join(Duration.ofSeconds(5)), "the undeploy did not return");
    }

    /** The undeploy lets a request in service finish before it destroys the servlet. */
    @Test
    void theUndeployLetsARequestInServiceFinishFirst() throws Exception {
        probe.holdService = true;
        deploy();
        CompletableFuture<HttpResponse<String>> response = getAsync();
        assertTrue(probe.serviceEntered.await(5, TimeUnit.SECONDS), SERVICE);
        Thread undeploy = Thread.ofVirtual().start(deployment::close);
        assertFalse(undeploy.join(Duration.ofMillis(500)), "the undeploy did not wait for the request in service");
        probe.serviceGate.countDown();
        assertEquals(200, response.get(5, TimeUnit.SECONDS).statusCode());
        assertTrue(undeploy.join(Duration.ofSeconds(5)), "the undeploy did not return");
        assertEquals(List.of(SERVICE, "service end", DESTROY), probe.events);
    }

    /** A request still in service after the grace does not hold the undeploy: it goes on, with a WARNING. */
    @Test
    void theUndeployDoesNotWaitForARequestPastItsGrace() throws Exception {
        probe.holdService = true;
        deploy();
        CompletableFuture<HttpResponse<String>> response = getAsync();
        assertTrue(probe.serviceEntered.await(5, TimeUnit.SECONDS), SERVICE);
        try (var log = LogCapture.of(VidocqServletContext.class.getName())) {
            Thread undeploy = Thread.ofVirtual().start(deployment::close);
            assertTrue(undeploy.join(Duration.ofSeconds(10)), "the undeploy waited past its grace");
            assertEquals(List.of(SERVICE, DESTROY), probe.events);
            assertTrue(log.warnings().stream().anyMatch(w -> w.contains("requests still in service (1)")),
                    log.warnings().toString());
        } finally {
            probe.serviceGate.countDown();
        }
        assertEquals(200, response.get(5, TimeUnit.SECONDS).statusCode());
    }

    /**
     * The grace of the upgraded connections (3 s) and that of the requests in service (2 s) both count from
     * the start of the undeploy: a stuck connection and a stuck request together hold it about 3 s before
     * {@code destroy()}, not 3 s and then 2 s more. The test does not time the whole undeploy, which a loaded
     * machine stretches: it reads when each wait gave up, from the log records of the context. The requests'
     * wait, counted from the undeploy's start, has already run out when the connections' wait ends, so it gives
     * up at once; counted from the end of the connections' wait, it would give up 2 s after it.
     */
    @Test
    void aStuckConnectionAndAStuckRequestShareTheUndeploysStart() throws Exception {
        probe.holdService = true;
        deploy();
        CompletableFuture<HttpResponse<String>> response = getAsync();
        assertTrue(probe.serviceEntered.await(5, TimeUnit.SECONDS), SERVICE);
        assertTrue(deployment.servletContext().registerUpgradedConnection(() -> {
            if (!stuckConnection.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
        }));
        try (var log = LogCapture.of(VidocqServletContext.class.getName())) {
            Thread undeploy = Thread.ofVirtual().start(deployment::close);
            assertTrue(undeploy.join(Duration.ofSeconds(15)), "the undeploy did not return");
            assertEquals(List.of(SERVICE, DESTROY), probe.events);

            List<String> warnings = log.warnings();
            List<Instant> instants = log.warningInstants();
            int connections = indexOfWarning(warnings, "upgraded connections were still closing");
            int requests = indexOfWarning(warnings, "requests still in service (1)");
            Duration gap = Duration.between(instants.get(connections), instants.get(requests));
            // Shared start: the second wait gives up right after the first. Consecutive graces: 2 s after it.
            assertTrue(gap.compareTo(Duration.ofSeconds(1)) < 0,
                    "the requests' wait gave up " + gap + " after the connections' wait: " + warnings);
        } finally {
            stuckConnection.countDown();
            probe.serviceGate.countDown();
        }
        assertEquals(200, response.get(5, TimeUnit.SECONDS).statusCode());
    }

    private static int indexOfWarning(List<String> warnings, String text) {
        for (int i = 0; i < warnings.size(); i++) {
            if (warnings.get(i).contains(text)) return i;
        }
        return fail("no warning with \"" + text + "\": " + warnings);
    }

    private void deploy() {
        var servlet = new ServletDecl("probe", ProbeServlet.class, () -> new ProbeServlet(probe), List.of(PATH),
                Map.of(), 1, true);
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/").servlet(servlet).build(),
                DeployOptions.defaults(getClass().getClassLoader()));
        var started = io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess.start(deployment.handler());
        server = started.server();
        port = started.port();
    }

    /**
     * A request refused by an undeploy: 503 with the container's plain-text body, never an error page of the
     * application, and {@code Retry-After} set to the undeploy's bound in whole seconds (BUG-20261115-06).
     */
    static void assertRefusedUntilTheUndeploysBound(HttpResponse<String> refused) {
        assertEquals(503, refused.statusCode());
        assertEquals("Service Unavailable", refused.body());
        assertEquals(Optional.of(Long.toString(VidocqServletContext.UNDEPLOY_RETRY_AFTER_SECONDS)),
                refused.headers().firstValue("Retry-After"), "Retry-After");
    }

    private HttpRequest request() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PATH)).GET().build();
    }

    private HttpResponse<String> get() throws IOException, InterruptedException {
        return client.send(request(), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> getAsync() {
        return client.sendAsync(request(), HttpResponse.BodyHandlers.ofString());
    }
}
