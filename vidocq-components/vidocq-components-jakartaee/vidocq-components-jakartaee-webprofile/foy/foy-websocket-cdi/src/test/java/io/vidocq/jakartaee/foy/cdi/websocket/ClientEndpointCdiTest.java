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
package io.vidocq.jakartaee.foy.cdi.websocket;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The CDI of the client endpoints (WEBSOCKET.md section 10.7), on Vauban and Chappe. The application connects to
 * itself: a text sent to {@code /start} names what connects, and {@code /peer} is the server it reaches, which says
 * {@code hello}, answers each text with itself, and closes on {@code bye}.
 */
class ClientEndpointCdiTest {

    private static final String IMPORTS = """
            import io.vidocq.jakartaee.foy.cdi.websocket.Events;
            import jakarta.annotation.*;
            import jakarta.enterprise.context.*;
            import jakarta.inject.*;
            import jakarta.interceptor.*;
            import jakarta.websocket.*;
            import jakarta.websocket.server.*;
            """;

    private static final Map<String, String> BEANS = Map.of(
            "Helper", """
                    @Dependent public class Helper {
                        public String shout(String text) { return text.toUpperCase(java.util.Locale.ROOT); }
                        @PreDestroy void end() { Events.add("helper ends"); }
                    }
                    """,
            "Call", """
                    @RequestScoped public class Call {
                        private final int id = Events.id();
                        public int id() { return id; }
                        @PreDestroy void end() { Events.add("call " + id + " ends"); }
                    }
                    """,
            "Peer", """
                    @ServerEndpoint("/peer") public class Peer {
                        @OnOpen public void open(Session session) { session.getAsyncRemote().sendText("hello"); }
                        @OnMessage public String message(String text, Session session) throws java.io.IOException {
                            if (text.equals("bye")) { session.close(); return null; }
                            return text;
                        }
                    }
                    """);

    @TempDir
    Path root;

    @BeforeEach
    void forget() {
        Events.clear();
    }

    /** @param connect what {@code /start} runs, with the {@code container} and the {@code peer}'s URI */
    private CdiApplication application(String connect, Map<String, String> sources) throws Exception {
        var all = new HashMap<String, String>();
        BEANS.forEach((name, source) -> all.put(name, IMPORTS + source));
        sources.forEach((name, source) -> all.put(name, IMPORTS + source));
        all.put("Start", IMPORTS + """
                @ServerEndpoint("/start") public class Start {
                    @OnMessage public String message(String port) throws Exception {
                        var container = ContainerProvider.getWebSocketContainer();
                        var peer = java.net.URI.create("ws://127.0.0.1:" + port + "/peer");
                        try {
                            %s
                            return "connected";
                        } catch (java.io.IOException | jakarta.websocket.DeploymentException e) {
                            return "failed";
                        }
                    }
                }
                """.formatted(connect));
        return new CdiApplication(root, all);
    }

    private static String start(CdiApplication application) throws InterruptedException {
        return application.connect("/start").ask(Integer.toString(application.port()));
    }

    @Test
    void anAnnotatedClientIsInjectedAndEndsWithItsConnection() throws Exception {
        try (var application = application("container.connectToServer(Listener.class, peer);",
                Map.of("Listener", """
                        @ClientEndpoint public class Listener {
                            @Inject Helper helper;
                            @OnMessage public String message(String text) {
                                Events.add(helper.shout(text));
                                return "bye";
                            }
                            @OnClose public void close() { Events.add("closed"); }
                            @PreDestroy void end() { Events.add("destroyed"); }
                        }
                        """))) {
            assertEquals("connected", start(application));

            assertEquals(List.of("HELLO", "closed", "destroyed", "helper ends"), Events.next(4));
        }
    }

    @Test
    void aProgrammaticClientWithAScopeIsInjectedAndEndsWithItsConnection() throws Exception {
        try (var application = application("container.connectToServer(Listener.class, null, peer);",
                Map.of("Listener", """
                        @Dependent public class Listener extends Endpoint {
                            @Inject Helper helper;
                            @Override public void onOpen(Session session, EndpointConfig config) {
                                session.addMessageHandler(String.class, text -> {
                                    Events.add(helper.shout(text));
                                    session.getAsyncRemote().sendText("bye");
                                });
                            }
                            @Override public void onClose(Session session, CloseReason reason) {
                                Events.add("closed");
                            }
                            @PreDestroy void end() { Events.add("destroyed"); }
                        }
                        """))) {
            assertEquals("connected", start(application));

            assertEquals(List.of("HELLO", "closed", "destroyed", "helper ends"), Events.next(4));
        }
    }

    @Test
    void anApplicationScopedClientServesEveryConnection() throws Exception {
        try (var application = application("container.connectToServer(Shared.class, peer);",
                Map.of("Shared", """
                        @ClientEndpoint @ApplicationScoped public class Shared {
                            private final java.util.concurrent.atomic.AtomicInteger messages =
                                    new java.util.concurrent.atomic.AtomicInteger();
                            @OnMessage public String message(String text) {
                                Events.add(text + messages.incrementAndGet());
                                return "bye";
                            }
                            @OnClose public void close() { Events.add("closed"); }
                            @PreDestroy void end() { Events.add("destroyed"); }
                        }
                        """))) {
            start(application);
            assertEquals(List.of("hello1", "closed"), Events.next(2));
            start(application);
            assertEquals(List.of("hello2", "closed"), Events.next(2));

            assertEquals(List.of(), Events.left());
        }
    }

    @Test
    void anInterceptorRunsAroundTheMethodsOfAClient() throws Exception {
        try (var application = application("container.connectToServer(Listener.class, peer);", Map.of(
                "Traced", """
                        @InterceptorBinding @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                        public @interface Traced {}
                        """,
                "Tracer", """
                        @Traced @Interceptor @Priority(1) public class Tracer {
                            @AroundInvoke Object trace(InvocationContext context) throws Exception {
                                Events.add("traced " + context.getMethod().getName());
                                return context.proceed();
                            }
                        }
                        """,
                "Listener", """
                        @ClientEndpoint public class Listener {
                            @Traced @OnMessage public void message(String text) { Events.add(text); }
                        }
                        """))) {
            start(application);

            assertEquals(List.of("traced message", "hello"), Events.next(2));
        }
    }

    /** {@code connectToServer} runs in the request context of {@code /start}, which the callbacks do not share. */
    @Test
    void eachCallbackOfAClientHasARequestContextOfItsOwn() throws Exception {
        try (var application = application("container.connectToServer(Listener.class, peer);",
                Map.of("Listener", """
                        @ClientEndpoint public class Listener {
                            @Inject Call call;
                            @OnOpen public void open() { Events.add("open " + call.id() + call.id()); }
                            @OnMessage public String message(String text) {
                                Events.add("message " + call.id());
                                return "bye";
                            }
                            @OnClose public void close() { Events.add("close " + call.id()); }
                        }
                        """))) {
            start(application);

            assertEquals(List.of("open 11", "call 1 ends", "message 2", "call 2 ends", "close 3", "call 3 ends"),
                    Events.next(6));
        }
    }

    @Test
    void aFailedConnectionDestroysTheClientItCreated() throws Exception {
        try (var application = application("container.connectToServer(Listener.class, peer.resolve(\"/none\"));",
                Map.of("Listener", """
                        @ClientEndpoint public class Listener {
                            @Inject Helper helper;
                            @OnOpen public void open() { Events.add("open"); }
                            @PreDestroy void end() { Events.add("destroyed"); }
                        }
                        """))) {
            assertEquals("failed", start(application));

            assertEquals(List.of("destroyed", "helper ends"), Events.next(2));
        }
    }

    /** The Javadoc of {@code connectToServer(Object, URI)}: no injection in an instance the application gives. */
    @Test
    void aGivenInstanceIsNeitherInjectedNorDestroyed() throws Exception {
        try (var application = application("container.connectToServer(new Listener(), peer);",
                Map.of("Listener", """
                        @ClientEndpoint public class Listener {
                            @Inject Helper helper;
                            @OnMessage public String message(String text) {
                                Events.add(text + " " + (helper == null));
                                return "bye";
                            }
                            @OnClose public void close() { Events.add("closed"); }
                            @PreDestroy void end() { Events.add("destroyed"); }
                        }
                        """))) {
            start(application);
            assertEquals(List.of("hello true", "closed"), Events.next(2));

            start(application);
            assertEquals(List.of("hello true", "closed"), Events.next(2));
        }
    }

    /** One class for both sides: the two annotations give it one scope. */
    @Test
    void aClassWithBothAnnotationsIsInjectedOnBothSides() throws Exception {
        try (var application = application("container.connectToServer(Both.class, peer.resolve(\"/both\"));",
                Map.of("Both", """
                        @ServerEndpoint("/both") @ClientEndpoint public class Both {
                            @Inject Helper helper;
                            @OnOpen public void open(Session session) {
                                session.getAsyncRemote().sendText(helper.shout("a"));
                            }
                            @OnMessage public void message(String text) { Events.add(helper.shout(text + "b")); }
                        }
                        """))) {
            assertEquals("connected", start(application));

            assertEquals(List.of("AB", "AB"), Events.next(2));
        }
    }
}
