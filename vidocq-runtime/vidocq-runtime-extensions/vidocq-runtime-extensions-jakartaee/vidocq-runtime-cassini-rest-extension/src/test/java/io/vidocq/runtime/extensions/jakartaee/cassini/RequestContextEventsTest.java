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
package io.vidocq.runtime.extensions.jakartaee.cassini;

import jakarta.enterprise.inject.spi.BeanManager;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeEngineExtension;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeListener;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeMountPoint;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeServerBootstrap;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountConfig;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.BeforeDestroyed;
import jakarta.enterprise.context.Destroyed;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.event.Observes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CDI 4.1 §6.7.1: the container fires {@code @Initialized}, {@code @BeforeDestroyed} and {@code @Destroyed} events for
 * the request scope, and a request served by Cassini on Chappe is one. Each mount ran its dispatches in a request
 * context of its own, which no container gave the events to, so no observer ever ran: the one that rolls back the
 * transaction a request left active neither, and each such request kept a connection of the pool (BUG-20261204-50).
 */
class RequestContextEventsTest {

    private static final String INITIALIZED = "initialized";
    private static final String BEFORE_DESTROYED = "before destroyed";
    private static final String DESTROYED = "destroyed";

    /** What happened during a request, and on which thread. */
    private record Step(String what, Thread thread) {}

    private static final BlockingQueue<Step> STEPS = new LinkedBlockingQueue<>();

    static void step(String what) {
        STEPS.add(new Step(what, Thread.currentThread()));
    }

    /** What a transaction or a resource holder does: it observes the life of each request. */
    @ApplicationScoped
    public static class RequestObserver {

        void started(@Observes @Initialized(RequestScoped.class) Object event) {
            step(INITIALIZED);
        }

        void ending(@Observes @BeforeDestroyed(RequestScoped.class) Object event) {
            step(BEFORE_DESTROYED);
        }

        void ended(@Observes @Destroyed(RequestScoped.class) Object event) {
            step(DESTROYED);
        }
    }

    @Path("/observed")
    @ApplicationScoped
    public static class ObservedResource {

        @GET
        @Path("/plain")
        public String plain() {
            step("plain");
            return "plain";
        }

        /** Answered by another thread than the one that called the method. */
        @GET
        @Path("/async")
        public CompletionStage<String> async() {
            step("async");
            return CompletableFuture.supplyAsync(() -> {
                step("completed");
                return "async";
            }, task -> Thread.ofVirtual().start(task));
        }

        @GET
        @Path("/events")
        @Produces(MediaType.SERVER_SENT_EVENTS)
        public void events(@Context SseEventSink sink, @Context Sse sse) throws IOException {
            try (sink) {
                sink.send(sse.newEvent("event"));
                step("event sent");
            }
        }
    }

    private final CassiniExtension cassini = new CassiniExtension();
    private final ChappeServerBootstrap servers = new ChappeServerBootstrap();
    private VaubanContainer container;
    private int port;

    @BeforeEach
    void start() {
        STEPS.clear();
        // The lookup of this module: no processor generated a component provider for the test classes
        container = VaubanContainer.builder().lookup(MethodHandles.lookup()).addBeanClass(RequestObserver.class)
                .addBeanClass(ObservedResource.class).build();
        ExtensionContext context = new StartedContext(container);
        new ChappeEngineExtension().configure(context.config());
        cassini.configure(context.config());
        cassini.onStart(context);
        // What ChappeMountConfigExtension does of vidocq.http.mount.declared.type=restful
        ChappeMountPoint.instance().mount("/declared", new CassiniMountHandlerProvider().create(
                new MountConfig("declared", "/declared", ChappeListener.DEFAULT, 0, context.config(), context)));
        servers.onStart(context);
        port = ChappeMountPoint.instance().boundPort(ChappeListener.DEFAULT).orElseThrow();
    }

    @AfterEach
    void stop() {
        servers.onStop();
        cassini.onStop();
        container.close();
    }

    @Test
    void theAutomaticMountFiresTheEventsOfEachRequest() throws Exception {
        assertEquals("plain", get("/observed/plain"));
        assertSteps(INITIALIZED, "plain", BEFORE_DESTROYED, DESTROYED);
        assertEquals("plain", get("/observed/plain"));
        assertSteps(INITIALIZED, "plain", BEFORE_DESTROYED, DESTROYED);
    }

    @Test
    void aDeclaredMountFiresTheEventsOfEachRequest() throws Exception {
        assertEquals("plain", get("/declared/observed/plain"));
        assertSteps(INITIALIZED, "plain", BEFORE_DESTROYED, DESTROYED);
    }

    /** The request ends with its response, on the thread it began on: a transaction is associated with a thread. */
    @Test
    void anAsynchronousRequestEndsOnceItsResponseIsKnown() throws Exception {
        assertEquals("async", get("/observed/async"));
        assertSteps(INITIALIZED, "async", "completed", BEFORE_DESTROYED, DESTROYED);
    }

    @Test
    void aStreamOfEventsEndsItsRequestOnceItIsClosed() throws Exception {
        assertTrue(get("/observed/events").contains("event"));
        assertSteps(INITIALIZED, "event sent", BEFORE_DESTROYED, DESTROYED);
    }

    /** The steps of one request, in order, the events of its context all on one thread; waits for the last of them. */
    private static void assertSteps(String... expected) throws InterruptedException {
        List<String> seen = new ArrayList<>();
        Thread began = null;
        for (String step : expected) {
            Step next = STEPS.poll(30, TimeUnit.SECONDS);
            assertNotNull(next, () -> "nothing after " + seen + ", expected " + step);
            seen.add(next.what());
            if (INITIALIZED.equals(next.what())) {
                began = next.thread();
            } else if (BEFORE_DESTROYED.equals(next.what()) || DESTROYED.equals(next.what())) {
                assertSame(began, next.thread(), next.what());
            }
        }
        assertEquals(List.of(expected), seen);
    }

    private String get(String path) throws IOException {
        // HttpURLConnection: this module does not read java.net.http
        var connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
        try (var body = connection.getInputStream()) {
            return new String(body.readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }

    /** The context of a boot whose only setting is a listener on a port the system gives; ChappeApplicationTest
     *  boots with it too. */
    record StartedContext(VaubanContainer container) implements ExtensionContext {

        @Override
        public BeanManager beanManager() {
            return container.getBeanManager();
        }

        @Override
        public <E> Optional<E> engine(Class<E> type) {
            return type.isInstance(container) ? Optional.of(type.cast(container)) : Optional.empty();
        }

        private static final Map<String, String> SETTINGS = Map.of("vidocq.http.port", "0", "vidocq.http.host",
                "127.0.0.1");

        @Override
        public VidocqConfig config() {
            return new VidocqConfig() {
                @Override
                public Optional<String> getValue(String key) {
                    return Optional.ofNullable(SETTINGS.get(key));
                }

                @Override
                public <T> Optional<T> getValue(String key, Class<T> type) {
                    return getValue(key).map(value -> type.cast(type == Integer.class ? Integer.valueOf(value) : value));
                }

                @Override
                public <T> List<T> getValues(String key, Class<T> elementType) {
                    return List.of();
                }

                @Override
                public Iterable<String> getPropertyNames() {
                    return SETTINGS.keySet();
                }

                @Override
                public Iterable<ConfigSource> getConfigSources() {
                    return List.of();
                }
            };
        }
    }
}
