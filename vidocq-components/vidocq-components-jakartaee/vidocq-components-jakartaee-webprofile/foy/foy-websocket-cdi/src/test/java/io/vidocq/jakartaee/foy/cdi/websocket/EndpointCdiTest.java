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
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The CDI of the endpoints (WEBSOCKET.md section 9.8), on Vauban and Chappe. */
class EndpointCdiTest {

    private static final String IMPORTS = """
            import io.vidocq.jakartaee.foy.cdi.websocket.Events;
            import jakarta.annotation.*;
            import jakarta.enterprise.context.*;
            import jakarta.inject.*;
            import jakarta.interceptor.*;
            import jakarta.websocket.*;
            import jakarta.websocket.server.*;
            """;

    /** A dependent object of an endpoint, and a bean of the request context: each says when it ends. */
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
                    """);

    @TempDir
    Path root;

    @BeforeEach
    void forget() {
        Events.clear();
    }

    private CdiApplication application(Map<String, String> sources) throws Exception {
        var all = new HashMap<String, String>();
        BEANS.forEach((name, source) -> all.put(name, IMPORTS + source));
        sources.forEach((name, source) -> all.put(name, IMPORTS + source));
        return new CdiApplication(root, all);
    }

    @Test
    void anAnnotatedEndpointIsInjectedAndEndsWithItsConnection() throws Exception {
        try (var application = application(Map.of("Echo", """
                @ServerEndpoint("/echo") public class Echo {
                    private final int id = Events.id();
                    @Inject Helper helper;
                    @OnMessage public String message(String text) { return id + helper.shout(text); }
                    @OnClose public void close() { Events.add("closed " + id); }
                    @PreDestroy void end() { Events.add("destroyed " + id); }
                }
                """))) {
            var first = application.connect("/echo");
            var second = application.connect("/echo");
            assertEquals("1A", first.ask("a"));
            assertEquals("2B", second.ask("b"));

            first.close();

            assertEquals(List.of("closed 1", "destroyed 1", "helper ends"), Events.next(3));
            assertEquals("2C", second.ask("c"));
            assertEquals(List.of(), Events.left());
        }
    }

    @Test
    void aProgrammaticEndpointWithAScopeIsInjectedAndEndsWithItsConnection() throws Exception {
        try (var application = application(Map.of("Echo", """
                @Dependent public class Echo extends Endpoint {
                    @Inject Helper helper;
                    @Override public void onOpen(Session session, EndpointConfig config) {
                        session.addMessageHandler(String.class,
                                text -> session.getAsyncRemote().sendText(helper.shout(text)));
                    }
                    @Override public void onClose(Session session, CloseReason reason) { Events.add("closed"); }
                    @PreDestroy void end() { Events.add("destroyed"); }
                }
                """, "Application", """
                public class Application implements ServerApplicationConfig {
                    @Override public java.util.Set<ServerEndpointConfig> getEndpointConfigs(
                            java.util.Set<Class<? extends Endpoint>> found) {
                        found.stream().map(Class::getSimpleName).sorted().forEach(Events::add);
                        return java.util.Set.of(ServerEndpointConfig.Builder.create(Echo.class, "/echo").build());
                    }
                    @Override public java.util.Set<Class<?>> getAnnotatedEndpointClasses(java.util.Set<Class<?>> found) {
                        return found;
                    }
                }
                """))) {
            assertEquals(List.of("Echo"), Events.left());
            var client = application.connect("/echo");
            assertEquals("A", client.ask("a"));

            client.close();

            assertEquals(List.of("closed", "destroyed", "helper ends"), Events.next(3));
        }
    }

    @Test
    void anApplicationScopedEndpointServesEveryConnection() throws Exception {
        try (var application = application(Map.of("Shared", """
                @ServerEndpoint("/shared") @ApplicationScoped public class Shared {
                    private final java.util.concurrent.atomic.AtomicInteger messages =
                            new java.util.concurrent.atomic.AtomicInteger();
                    @OnMessage String message(String text) { return text + messages.incrementAndGet(); }
                    @OnClose public void close() { Events.add("closed"); }
                    @PreDestroy void end() { Events.add("destroyed"); }
                }
                """))) {
            var first = application.connect("/shared");
            assertEquals("a1", first.ask("a"));
            first.close();
            assertEquals(List.of("closed"), Events.next(1));

            assertEquals("b2", application.connect("/shared").ask("b"));
            assertEquals(List.of(), Events.left());
        }
    }

    @Test
    void anInterceptorRunsAroundTheMethodsOfAnEndpoint() throws Exception {
        try (var application = application(Map.of(
                "Traced", """
                        @InterceptorBinding @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                        public @interface Traced {}
                        """,
                "Tracer", """
                        @Traced @Interceptor @Priority(1) public class Tracer {
                            @AroundInvoke Object trace(InvocationContext context) throws Exception {
                                return "traced " + context.proceed();
                            }
                        }
                        """,
                "Echo", """
                        @ServerEndpoint("/echo") public class Echo {
                            @Traced @OnMessage public String message(String text) { return text; }
                        }
                        """))) {
            assertEquals("traced a", application.connect("/echo").ask("a"));
        }
    }

    @Test
    void eachCallbackHasARequestContextOfItsOwn() throws Exception {
        try (var application = application(Map.of("Calls", """
                @ServerEndpoint("/calls") public class Calls {
                    @Inject Call call;
                    @OnOpen public void open() { Events.add("open " + call.id() + call.id()); }
                    @OnMessage public String message(String text) {
                        Events.add("message " + call.id());
                        if (text.equals("fail")) throw new IllegalStateException(text);
                        return text;
                    }
                    @OnError public void error(Session session, Throwable error) {
                        Events.add("error " + call.id());
                        session.getAsyncRemote().sendText("failed");
                    }
                    @OnClose public void close() { Events.add("close " + call.id()); }
                }
                """))) {
            var client = application.connect("/calls");
            assertEquals(List.of("open 11", "call 1 ends"), Events.next(2));
            client.ask("a");
            assertEquals(List.of("message 2", "call 2 ends"), Events.next(2));
            // The error of a message is part of its callback.
            assertEquals("failed", client.ask("fail"));
            assertEquals(List.of("message 3", "error 3", "call 3 ends"), Events.next(3));
            client.close();
            assertEquals(List.of("close 4", "call 4 ends"), Events.next(2));
        }
    }

    @Test
    void aSendHandlerHasARequestContext() throws Exception {
        try (var application = application(Map.of("Sender", """
                @ServerEndpoint("/sender") public class Sender {
                    @Inject Call call;
                    @OnMessage public void message(String text, Session session) {
                        session.getAsyncRemote().sendText(text, sent -> Events.add("sent " + (call.id() > 0)));
                    }
                }
                """))) {
            assertEquals("a", application.connect("/sender").ask("a"));
            assertEquals(List.of("sent true", "call 1 ends"), Events.next(2));
        }
    }

    @Test
    void aRefusedHandshakeDestroysTheEndpointItCreated() throws Exception {
        try (var application = application(Map.of("Broken", """
                public class Broken implements Encoder.Text<StringBuilder> {
                    public Broken() { throw new IllegalStateException("no encoder"); }
                    @Override public String encode(StringBuilder text) { return ""; }
                }
                """, "Echo", """
                @ServerEndpoint(value = "/echo", encoders = Broken.class) public class Echo {
                    @Inject Helper helper;
                    @PreDestroy void end() { Events.add("destroyed"); }
                }
                """))) {
            assertThrows(CompletionException.class, () -> application.connect("/echo"));

            assertEquals(List.of("destroyed", "helper ends"), Events.next(2));
        }
    }

    @Test
    void aSingletonEndpointKeepsItsDependentObjectsWhenAConnectionEnds() throws Exception {
        try (var application = application(Map.of("One", """
                @ServerEndpoint("/one") @Singleton public class One {
                    private final int id = Events.id();
                    @Inject Helper helper;
                    @OnMessage public String message(String text) { return id + helper.shout(text); }
                    @OnClose public void close() { Events.add("closed"); }
                    @PreDestroy void end() { Events.add("destroyed"); }
                }
                """))) {
            var first = application.connect("/one");
            assertEquals("1A", first.ask("a"));
            first.close();
            assertEquals(List.of("closed"), Events.next(1));

            assertEquals("1B", application.connect("/one").ask("b"));
            assertEquals(List.of(), Events.left());
        }
    }

    @Test
    void anEndpointItsConfiguratorSharesOutlivesAConnection() throws Exception {
        try (var application = application(Map.of("One", """
                @ServerEndpoint(value = "/one", configurator = Sharing.class) public class One {
                    private final int id = Events.id();
                    @Inject Helper helper;
                    @OnMessage public String message(String text) { return id + helper.shout(text); }
                    @OnClose public void close() { Events.add("closed"); }
                    @PreDestroy void end() { Events.add("destroyed"); }
                }
                """, "Sharing", """
                public class Sharing extends ServerEndpointConfig.Configurator {
                    private Object shared;
                    @Override public synchronized <T> T getEndpointInstance(Class<T> type)
                            throws InstantiationException {
                        if (shared == null) shared = super.getEndpointInstance(type);
                        return type.cast(shared);
                    }
                }
                """))) {
            var first = application.connect("/one");
            assertEquals("1A", first.ask("a"));
            first.close();
            assertEquals(List.of("closed"), Events.next(1));

            assertEquals("1B", application.connect("/one").ask("b"));
            assertEquals(List.of(), Events.left());
        }
    }

    @Test
    void aConfiguratorThatLeavesTheInstancesToFoyDoesNotChangeTheirEnd() throws Exception {
        try (var application = application(Map.of("Echo", """
                @ServerEndpoint(value = "/echo", configurator = Naming.class) public class Echo {
                    @OnMessage public String message(String text) { return text; }
                    @PreDestroy void end() { Events.add("destroyed"); }
                }
                """, "Naming", """
                public class Naming extends ServerEndpointConfig.Configurator {
                    @Override public void modifyHandshake(ServerEndpointConfig config, HandshakeRequest request,
                            HandshakeResponse response) { Events.add("handshake"); }
                }
                """))) {
            var client = application.connect("/echo");
            assertEquals("a", client.ask("a"));
            client.close();
            assertEquals(List.of("handshake", "destroyed"), Events.next(2));
        }
    }
}
