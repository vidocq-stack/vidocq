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

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code connectToServer} with {@code @ClientEndpoint} classes, compiled with Foy's processor and without it
 * (WEBSOCKET.md section 10.7).
 */
@Timeout(60)
class AnnotatedClientEndToEndTest {

    private static final String SERVER = """
            package app;
            import jakarta.websocket.*;
            import jakarta.websocket.server.*;
            @ServerEndpoint(value = "/upper", subprotocols = "chat")
            public class Server {
                @OnOpen public void open(Session s) throws java.io.IOException {
                    s.getBasicRemote().sendText("welcome");
                }
                @OnMessage public String message(String m) { return m.toUpperCase(); }
            }
            """;

    private static final String CLIENT = """
            package app;
            import io.vidocq.jakartaee.foy.websocket.it.Events;
            import jakarta.websocket.*;
            import java.util.*;
            @ClientEndpoint(subprotocols = "chat", encoders = WordText.class, decoders = WordText.class,
                    configurator = Client.Own.class)
            public class Client {
                public static class Own extends ClientEndpointConfig.Configurator {
                    @Override public void beforeRequest(Map<String, List<String>> headers) {
                        Events.add("before " + headers.get("Sec-WebSocket-Protocol"));
                    }
                }
                private int count;
                @OnOpen public void open(Session s, EndpointConfig c) {
                    Events.add("open " + s.getNegotiatedSubprotocol() + " " + (c instanceof ClientEndpointConfig));
                }
                @OnMessage public Word message(Word w) {
                    Events.add("heard " + w.text());
                    return count++ == 0 ? new Word("reply") : null;
                }
                @OnClose public void close(CloseReason r) { Events.add("closed " + r.getCloseCode().getCode()); }
                @OnError public void error(Throwable t) { Events.add(t); }
            }
            """;

    private static final String WORD = "package app; public record Word(String text) {}";

    private static final String WORD_TEXT = """
            package app;
            import jakarta.websocket.*;
            public class WordText implements Encoder.Text<Word>, Decoder.Text<Word> {
                public String encode(Word w) { return w.text(); }
                public Word decode(String s) { return new Word(s); }
                public boolean willDecode(String s) { return true; }
                public void init(EndpointConfig c) {}
                public void destroy() {}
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

    private ServerContainer start(boolean processor, Map<String, String> sources) throws Exception {
        if (processor) {
            application.archive(sources);
        } else {
            application.archiveWithoutProcessor(sources);
        }
        server = WebSocketTestServer.builder(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                try {
                    container(event.getServletContext()).addEndpoint(application.type("app.Server"));
                } catch (DeploymentException | ClassNotFoundException e) {
                    throw new IllegalStateException(e);
                }
            }
        }).classLoader(application.loader()).start();
        return container(server.context());
    }

    private static ServerContainer container(ServletContext context) {
        return (ServerContainer) context.getAttribute(ServerContainer.class.getName());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClassAndAnInstanceTalkToTheServer(boolean processor) throws Exception {
        ServerContainer container = start(processor, Map.of("app.Server", SERVER, "app.Client", CLIENT, "app.Word", WORD,
                "app.WordText", WORD_TEXT));
        Class<?> client = application.type("app.Client");
        URI uri = server.uri("ws", "/upper");

        try (Session session = container.connectToServer(client, uri)) {
            assertConversation(session);
        }
        assertEquals("closed 1000", Events.next());

        try (Session session = container.connectToServer(client.getConstructor().newInstance(), uri)) {
            assertConversation(session);
        }
        assertEquals("closed 1000", Events.next());
        assertTrue(Events.isEmpty());
    }

    private static void assertConversation(Session session) throws InterruptedException {
        assertTrue(session.isOpen());
        assertEquals("before [chat]", Events.next());
        assertEquals("open chat true", Events.next());
        assertEquals("heard welcome", Events.next());
        assertEquals("heard REPLY", Events.next());
    }

    /** One class may be both: each side reads its own annotation. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClassMayBeBothEndpoints(boolean processor) throws Exception {
        String both = SERVER.replace("@ServerEndpoint", "@ClientEndpoint @ServerEndpoint")
                .replace("return m.toUpperCase();",
                        "io.vidocq.jakartaee.foy.websocket.it.Events.add(m); return m.length() > 20 ? null : m + \" \" + m;");
        ServerContainer container = start(processor, Map.of("app.Server", both));

        try (Session session = container.connectToServer(application.type("app.Server"), server.uri("ws", "/upper"))) {
            assertEquals("", session.getNegotiatedSubprotocol());
            assertEquals("welcome", Events.next());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClassThatIsNoClientEndpointIsRefused(boolean processor) throws Exception {
        ServerContainer container = start(processor, Map.of("app.Server", SERVER));
        Class<?> type = application.type("app.Server");
        Object instance = type.getConstructor().newInstance();
        URI uri = server.uri("ws", "/upper");

        for (var refused : new DeploymentException[] {
                assertThrows(DeploymentException.class, () -> container.connectToServer(type, uri)),
                assertThrows(DeploymentException.class, () -> container.connectToServer(instance, uri))}) {
            assertTrue(refused.getMessage().contains("app.Server is not a public concrete class annotated with "
                    + "@ClientEndpoint"), refused::getMessage);
        }
    }
}
