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
package io.vidocq.jakartaee.foy.websocket.it;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.WebSocketHandshakeException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which endpoints an application deploys: by scan, by its choice, by code (WEBSOCKET.md section 9.5). */
@Timeout(60)
class EndpointDeploymentEndToEndTest {

    private static final String PROGRAMMATIC = """
            package app;
            import jakarta.websocket.*;
            public class Programmatic extends Endpoint {
                @Override public void onOpen(Session s, EndpointConfig c) {
                    s.addMessageHandler(String.class, m -> s.getAsyncRemote().sendText("programmatic " + m));
                }
            }
            """;

    @TempDir Path tmp;

    private CompiledApplication application;
    private WebSocketTestServer server;

    @BeforeEach
    void create() {
        Events.clear();
        application = new CompiledApplication(tmp);
    }

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            server.close();
        }
        application.close();
    }

    // ---------------------------------------------------------------- scan

    @Test
    void withoutAChoiceTheAnnotatedEndpointsAreDeployedAndNoOther() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one"), "app.Programmatic", PROGRAMMATIC))
                .archive(Map.of("lib.Two", echo("lib", "Two", "/two")));

        start(nothing());

        assertEquals("One x", answer("/one"));
        assertEquals("Two x", answer("/two"));
    }

    @Test
    void anApplicationMayChooseItsEndpoints() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one"), "app.Two", echo("app", "Two", "/two"),
                "app.Programmatic", PROGRAMMATIC, "app.Choice", choice("app", """
                        return Set.of(ServerEndpointConfig.Builder.create(Programmatic.class, "/programmatic").build());
                        """, """
                        Set<Class<?>> chosen = new HashSet<>(scanned);
                        chosen.remove(Two.class);
                        return chosen;
                        """)));

        start(nothing());

        assertEquals("app endpoints [app.Programmatic]", Events.next());
        assertEquals("app annotated [app.One, app.Two]", Events.next());
        assertEquals("One x", answer("/one"));
        assertEquals("programmatic x", answer("/programmatic"));
        assertNotFound("/two");
    }

    @Test
    void eachChoiceIsMadeAmongTheClassesOfItsArchive() throws Exception {
        String all = "return scanned;";
        application.archive(Map.of("app.One", echo("app", "One", "/one"), "app.Choice", choice("app", "return null;", all)))
                .archive(Map.of("lib.Two", echo("lib", "Two", "/two"), "lib.Choice", choice("lib", "return Set.of();", all)))
                .archive(Map.of("other.Three", echo("other", "Three", "/three")));

        start(nothing());

        assertEquals(List.of("app endpoints []", "app annotated [app.One]", "lib endpoints []",
                "lib annotated [lib.Two]"), List.of(Events.next(), Events.next(), Events.next(), Events.next()));
        assertEquals("One x", answer("/one"));
        assertEquals("Two x", answer("/two"));
        assertNotFound("/three");
    }

    @Test
    void twoEndpointsOfOnePathStopTheApplication() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/{a}"), "app.Two", echo("app", "Two", "/{b}")));

        String refusal = refusal(assertThrows(Exception.class, () -> start(nothing())));

        assertTrue(refusal.contains("app.Two") && refusal.contains("/{b}") && refusal.contains("/{a}"), refusal);
    }

    @Test
    void anEndpointThatIsNotPublicIsLeftOut() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one"),
                "app.Two", echo("app", "Two", "/two").replace("public class", "class")));

        List<String> warnings = startAndReadWarnings();

        assertEquals("One x", answer("/one"));
        assertNotFound("/two");
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains("app.Two") && warnings.getFirst().contains("public"),
                warnings::toString);
    }

    /** A jar of a library: its class files say what the processor would have read (WEBSOCKET.md section 9.4). */
    @Test
    void anEndpointCompiledWithoutTheProcessorIsDeployed() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one")))
                .archiveWithoutProcessor(Map.of("lib.Two", echo("lib", "Two", "/two")));

        List<String> warnings = startAndReadWarnings();

        assertEquals("One x", answer("/one"));
        assertEquals("Two x", answer("/two"));
        assertEquals(List.of(), warnings);
    }

    @Test
    void aMalformedEndpointCompiledWithoutTheProcessorStopsTheApplication() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one")))
                .archiveWithoutProcessor(Map.of("lib.Two", echo("lib", "Two", "/two")
                        .replace("text(String m)", "text(java.util.Date m)")));

        String refusal = refusal(assertThrows(Exception.class, () -> start(nothing())));

        assertTrue(refusal.contains("lib.Two.text: no decoder of the endpoint gives a java.util.Date"), refusal);
    }

    // ---------------------------------------------------------------- code

    @Test
    void theSameClassGivenByCodeIsDeployedOnce() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one")));

        start(container -> {
            container.addEndpoint(application.type("app.One"));
            container.addEndpoint(application.type("app.One"));
        });

        assertEquals("One x", answer("/one"));
    }

    @Test
    void anEndpointAddedLaterIsServedAndARefusedOneLeavesTheOthers() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one"), "app.Late", echo("app", "Late", "/late"),
                "app.Same", echo("app", "Same", "/one"),
                "app.Choice", choice("app", "return Set.of();", "return Set.of(One.class);")));
        start(nothing());
        var container = (ServerContainer) server.context().getAttribute(ServerContainer.class.getName());

        container.addEndpoint(application.type("app.Late"));
        assertThrows(DeploymentException.class, () -> container.addEndpoint(application.type("app.Same")));

        assertEquals("Late x", answer("/late"));
        assertEquals("One x", answer("/one"));
    }

    /** Jakarta WebSocket 2.2 section 5.2.1, even when the application keeps the refusal to itself. */
    @Test
    void anEndpointRefusedDuringTheDeploymentEndsTheOthers() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one"), "app.Late", echo("app", "Late", "/late"),
                "app.Same", echo("app", "Same", "/one"),
                "app.Choice", choice("app", "return Set.of();", "return Set.of(One.class);")));
        start(container -> {
            assertThrows(DeploymentException.class, () -> container.addEndpoint(application.type("app.Same")));
            assertThrows(DeploymentException.class, () -> container.addEndpoint(application.type("app.Late")));
        });
        var container = (ServerContainer) server.context().getAttribute(ServerContainer.class.getName());

        assertNotFound("/one");
        assertThrows(DeploymentException.class, () -> container.addEndpoint(application.type("app.Late")));
        assertNotFound("/late");
    }

    @Test
    void anAnnotatedEndpointMayBeDeployedOnAnotherPathByItsConfiguration() throws Exception {
        application.archive(Map.of("app.One", echo("app", "One", "/one")));

        start(container -> container.addEndpoint(
                ServerEndpointConfig.Builder.create(application.type("app.One"), "/other").build()));

        assertEquals("One x", answer("/one"));
        assertEquals("One x", answer("/other"));
    }

    @Test
    void aClassThatIsNoEndpointIsRefusedInAConfiguration() throws Exception {
        application.archive(Map.of("app.Plain", "package app; public class Plain {}"));
        start(nothing());
        var container = (ServerContainer) server.context().getAttribute(ServerContainer.class.getName());
        var config = ServerEndpointConfig.Builder.create(application.type("app.Plain"), "/plain").build();

        String message = assertThrows(DeploymentException.class, () -> container.addEndpoint(config)).getMessage();

        assertTrue(message.contains("app.Plain"), message);
    }

    @Test
    void aClassThatIsNoAnnotatedEndpointIsRefused() throws Exception {
        application.archive(Map.of("app.Plain", "package app; public class Plain {}", "app.Programmatic", PROGRAMMATIC,
                "app.Hidden", echo("app", "Hidden", "/hidden").replace("public class", "class")));
        start(nothing());
        var container = (ServerContainer) server.context().getAttribute(ServerContainer.class.getName());

        for (String name : List.of("app.Plain", "app.Programmatic", "app.Hidden")) {
            Class<?> type = application.type(name);
            String message = assertThrows(DeploymentException.class, () -> container.addEndpoint(type)).getMessage();
            assertTrue(message.contains(name), message);
        }
    }

    // ---------------------------------------------------------------- configurator

    @Test
    void aConfiguratorThatCannotBeCreatedStopsTheApplication() throws Exception {
        application.archive(Map.of("app.E", configured("""
                public Own() { throw new IllegalStateException("no such luck"); }
                """)));

        String refusal = refusal(assertThrows(Exception.class, () -> start(nothing())));

        assertTrue(refusal.contains("app.E") && refusal.contains("app.E$Own"), refusal);
    }

    @Test
    void aConfiguratorThatGivesAnotherObjectRefusesTheHandshake() throws Exception {
        application.archive(Map.of("app.E", configured("""
                @SuppressWarnings("unchecked")
                @Override public <T> T getEndpointInstance(Class<T> type) { return (T) "not an E"; }
                """)));

        List<String> warnings;
        try (LogLines log = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            start(nothing());
            assertRefused(500, "/e");
            warnings = List.copyOf(log.messages());
        }

        assertTrue(warnings.getFirst().contains("app.E"), warnings::toString);
    }

    // ---------------------------------------------------------------- helpers

    private static String configured(String members) {
        return """
                package app;
                import jakarta.websocket.server.*;
                @ServerEndpoint(value = "/e", configurator = E.Own.class)
                public class E {
                    public static class Own extends ServerEndpointConfig.Configurator {
                        %s
                    }
                }
                """.formatted(members);
    }

    @FunctionalInterface
    private interface AtStart {
        void with(ServerContainer container) throws Exception;
    }

    private static AtStart nothing() {
        return _ -> { };
    }

    private void start(AtStart atStart) throws Exception {
        var builder = WebSocketTestServer.builder(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                try {
                    atStart.with((ServerContainer) event.getServletContext()
                            .getAttribute(ServerContainer.class.getName()));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }).classLoader(application.loader());
        application.archives().forEach(builder::applicationRoot);
        server = builder.start();
    }

    private List<String> startAndReadWarnings() throws Exception {
        try (LogLines log = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            start(nothing());
            return List.copyOf(log.messages());
        }
    }

    private String answer(String path) throws Exception {
        return TestClient.connect(server.uri("ws", path)).text("x").next();
    }

    private void assertNotFound(String path) {
        assertRefused(404, path);
    }

    private void assertRefused(int status, String path) {
        var thrown = assertThrows(ExecutionException.class, () -> TestClient.connect(server.uri("ws", path)));
        assertEquals(status, assertInstanceOf(WebSocketHandshakeException.class, thrown.getCause())
                .getResponse().statusCode());
    }

    /** The message of the {@link DeploymentException} in the causes of {@code thrown}. */
    private static String refusal(Throwable thrown) {
        Throwable cause = thrown;
        while (cause != null && !(cause instanceof DeploymentException)) {
            cause = cause.getCause();
        }
        return assertInstanceOf(DeploymentException.class, cause, thrown::toString).getMessage();
    }

    /** An endpoint that answers a message with its name and the message. */
    private static String echo(String pkg, String name, String path) {
        return """
                package %s;
                @jakarta.websocket.server.ServerEndpoint("%s")
                public class %s {
                    @jakarta.websocket.OnMessage public String text(String m) { return "%s " + m; }
                }
                """.formatted(pkg, path, name, name);
    }

    /** A {@code ServerApplicationConfig} that tells what it gets, and answers with these bodies. */
    private static String choice(String pkg, String endpoints, String annotated) {
        return """
                package %1$s;
                import io.vidocq.jakartaee.foy.websocket.it.Events;
                import jakarta.websocket.Endpoint;
                import jakarta.websocket.server.*;
                import java.util.*;
                public class Choice implements ServerApplicationConfig {
                    private static String names(Collection<? extends Class<?>> types) {
                        return types.stream().map(Class::getName).sorted().toList().toString();
                    }
                    public Set<ServerEndpointConfig> getEndpointConfigs(Set<Class<? extends Endpoint>> scanned) {
                        Events.add("%1$s endpoints " + names(scanned));
                        %2$s
                    }
                    public Set<Class<?>> getAnnotatedEndpointClasses(Set<Class<?>> scanned) {
                        Events.add("%1$s annotated " + names(scanned));
                        %3$s
                    }
                }
                """.formatted(pkg, endpoints, annotated);
    }
}
