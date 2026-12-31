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
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Extension;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code connectToServer} with programmatic endpoints, from an application to itself (WEBSOCKET.md section 10.6). */
@Timeout(60)
class ClientEndToEndTest {

    /** Greets each client, then echoes; tells the close it hears. */
    public static final class Greeter extends Endpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            var _ = session.getAsyncRemote().sendText("welcome");
            session.addMessageHandler(String.class, m -> {
                var _ = session.getAsyncRemote().sendText("echo " + m);
            });
        }

        @Override
        public void onClose(Session session, CloseReason reason) {
            Events.add("server closed " + reason.getCloseCode().getCode());
        }
    }

    /** Chooses {@code chat} and shows what the client sent. */
    public static final class Curious extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            Events.add("token " + request.getHeaders().get("X-Token"));
            Events.add("extensions " + request.getHeaders().get("Sec-WebSocket-Extensions"));
            response.getHeaders().put("X-Answer", List.of("yes"));
        }
    }

    /** Hears one connection. */
    public static class Client extends Endpoint {
        final BlockingQueue<Object> heard = new LinkedBlockingQueue<>();

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            session.addMessageHandler(String.class, heard::add);
        }

        @Override
        public void onClose(Session session, CloseReason reason) {
            heard.add(reason);
        }

        @Override
        public void onError(Session session, Throwable error) {
            heard.add(error);
        }

        Object next() throws InterruptedException {
            Object event = heard.poll(30, TimeUnit.SECONDS);
            assertNotNull(event, "nothing heard");
            return event;
        }
    }

    /** One Foy creates. */
    public static final class Created extends Client {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            super.onOpen(session, config);
            Events.add(this);
        }
    }

    private static final ClientEndpointConfig PLAIN = ClientEndpointConfig.Builder.create().build();

    private WebSocketTestServer server;
    private WebSocketContainer container;

    @BeforeEach
    void start() throws Exception {
        Events.clear();
        server = WebSocketTestServer.start(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                deploy(event.getServletContext());
            }
        });
        container = containerOf(server.context());
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static ServerContainer containerOf(ServletContext context) {
        return (ServerContainer) context.getAttribute(ServerContainer.class.getName());
    }

    private static void deploy(ServletContext context) {
        try {
            containerOf(context).addEndpoint(ServerEndpointConfig.Builder.create(Greeter.class, "/greeter").build());
            containerOf(context).addEndpoint(ServerEndpointConfig.Builder.create(Greeter.class, "/curious")
                    .subprotocols(List.of("chat")).configurator(new Curious()).build());
        } catch (DeploymentException e) {
            throw new IllegalStateException(e);
        }
    }

    private URI uri(String path) {
        return server.uri("ws", path);
    }

    // ---------------------------------------------------------------- a connection

    @Test
    void aHandlerRegisteredInOnOpenMissesNoMessage() throws Exception {
        var client = new Client();

        try (Session session = container.connectToServer(client, PLAIN, uri("/greeter?a=1&b=x%20y&a=2"))) {
            session.getBasicRemote().sendText("hello");

            assertEquals("welcome", client.next());
            assertEquals("echo hello", client.next());
            assertTrue(session.isOpen());
            assertSame(container, session.getContainer());
            assertEquals(uri("/greeter?a=1&b=x%20y&a=2"), session.getRequestURI());
            assertEquals("a=1&b=x%20y&a=2", session.getQueryString());
            assertEquals(Map.of("a", List.of("1", "2"), "b", List.of("x y")), session.getRequestParameterMap());
            assertEquals(Map.of(), session.getPathParameters());
            assertEquals("", session.getNegotiatedSubprotocol());
            assertEquals("13", session.getProtocolVersion());
            assertFalse(session.isSecure());
            assertEquals(server.port(), ((InetSocketAddress) session.getUserProperties()
                    .get("jakarta.websocket.endpoint.remoteAddress")).getPort());
            assertInstanceOf(InetSocketAddress.class, session.getUserProperties()
                    .get("jakarta.websocket.endpoint.localAddress"));
        }

        assertEquals(CloseCodes.NORMAL_CLOSURE, ((CloseReason) client.next()).getCloseCode());
        assertEquals("server closed 1000", Events.next());
    }

    @Test
    void theContainerCreatesTheEndpointOfAClass() throws Exception {
        try (var _ = container.connectToServer(Created.class, PLAIN, uri("/greeter"))) {
            assertEquals("welcome", ((Client) Events.next()).next());
        }
    }

    @Test
    void theOpenSessionsAreThoseOfTheEndpointClass() throws Exception {
        try (Session one = container.connectToServer(new Client(), PLAIN, uri("/greeter"));
             Session two = container.connectToServer(new Client(), null, uri("/greeter"));
             Session other = container.connectToServer(Created.class, PLAIN, uri("/greeter"))) {

            assertEquals(Set.of(one, two), one.getOpenSessions());
            assertEquals(Set.of(other), other.getOpenSessions());
        }
    }

    // ---------------------------------------------------------------- the handshake

    /** Adds a header, and hears the answer. */
    private static final class Negotiator extends ClientEndpointConfig.Configurator {
        private final BlockingQueue<Map<String, List<String>>> answers = new LinkedBlockingQueue<>();

        @Override
        public void beforeRequest(Map<String, List<String>> headers) {
            assertEquals(List.of("other, chat"), headers.get("sec-websocket-protocol"));
            headers.put("X-Token", List.of("secret"));
        }

        @Override
        public void afterResponse(HandshakeResponse hr) {
            answers.add(hr.getHeaders());
        }
    }

    private record Offer(String getName, List<Extension.Parameter> getParameters) implements Extension {
    }

    private record Value(String getName, String getValue) implements Extension.Parameter {
    }

    @Test
    void theConfiguratorSeesTheRequestAndTheAnswer() throws Exception {
        var negotiator = new Negotiator();
        var config = ClientEndpointConfig.Builder.create().preferredSubprotocols(List.of("other", "chat"))
                .extensions(List.of(new Offer("x-one", List.of(new Value("size", "8"), new Value("fast", null))),
                        new Offer("x-two", List.of())))
                .configurator(negotiator).build();

        try (Session session = container.connectToServer(new Client(), config, uri("/curious"))) {
            assertEquals("chat", session.getNegotiatedSubprotocol());
            assertEquals(List.of(), session.getNegotiatedExtensions());
        }

        assertEquals("token [secret]", Events.next());
        assertEquals("extensions [x-one;size=8;fast, x-two]", Events.next());
        Map<String, List<String>> answer = negotiator.answers.take();
        assertEquals(List.of("yes"), answer.get("x-answer"));
        assertNotNull(answer.get("Sec-WebSocket-Accept"));
    }

    /** The TCK asks for it (urimatching, noMatch4ACDETest): the server is there, the endpoint is not. */
    @Test
    void aRefusalIsADeploymentException() {
        var negotiator = new Negotiator();
        var config = ClientEndpointConfig.Builder.create().preferredSubprotocols(List.of("other", "chat"))
                .configurator(negotiator).build();
        var client = new Client();
        URI nowhere = uri("/nowhere?token=secret");

        var refused = assertThrows(DeploymentException.class,
                () -> container.connectToServer(client, config, nowhere));

        assertTrue(refused.getMessage().contains("404"), refused::getMessage);
        assertFalse(refused.getMessage().contains("nowhere"), refused::getMessage);
        assertEquals(1, negotiator.answers.size());
        assertTrue(client.heard.isEmpty(), client.heard::toString);
    }

    @Test
    void nobodyListening() throws Exception {
        int port;
        try (var free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        URI closed = URI.create("ws://127.0.0.1:" + port + "/");
        var client = new Client();

        assertThrows(IOException.class, () -> container.connectToServer(client, PLAIN, closed));
    }

    // ---------------------------------------------------------------- what is wrong before any connection

    @Test
    void aWrongUriOrTimeoutIsADeploymentException() {
        var client = new Client();
        var http = URI.create("http://127.0.0.1/");
        URI greeter = uri("/greeter");
        var slow = ClientEndpointConfig.Builder.create().build();
        slow.getUserProperties().put("io.vidocq.foy.websocket.client.connect-timeout", "soon");

        assertThrows(DeploymentException.class, () -> container.connectToServer(client, PLAIN, http));
        var refused = assertThrows(DeploymentException.class, () -> container.connectToServer(client, slow, greeter));
        assertTrue(refused.getMessage().contains("connect-timeout"), refused::getMessage);
    }

    /** Fails before the request, or after the answer. */
    private static ClientEndpointConfig failing(boolean before) {
        return ClientEndpointConfig.Builder.create().configurator(new ClientEndpointConfig.Configurator() {
            @Override
            public void beforeRequest(Map<String, List<String>> headers) {
                if (before) {
                    throw new IllegalStateException("on purpose");
                }
            }

            @Override
            public void afterResponse(HandshakeResponse response) {
                throw new IllegalStateException("on purpose");
            }
        }).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aConfiguratorThatFailsIsAnIoException(boolean before) {
        var client = new Client();
        URI greeter = uri("/greeter");
        ClientEndpointConfig config = failing(before);

        var failure = assertThrows(IOException.class, () -> container.connectToServer(client, config, greeter));

        assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertTrue(client.heard.isEmpty());
    }

    /** It implements none of the encoder interfaces. */
    public static final class NoEncoder implements Encoder {
    }

    @Test
    void anEncoderThatEncodesNothingIsADeploymentException() {
        var client = new Client();
        URI greeter = uri("/greeter");
        var config = ClientEndpointConfig.Builder.create().encoders(List.of(NoEncoder.class)).build();

        var refused = assertThrows(DeploymentException.class, () -> container.connectToServer(client, config, greeter));

        assertTrue(refused.getMessage().contains(NoEncoder.class.getName()), refused::getMessage);
        assertTrue(Events.isEmpty());
    }

    /** A server that never answers: the handshake timeout of the configuration ends the wait. */
    @Test
    void theHandshakeTimeoutIsAUserProperty() throws Exception {
        try (var silent = new ServerSocket(0)) {
            var config = ClientEndpointConfig.Builder.create().build();
            config.getUserProperties().put("io.vidocq.foy.websocket.client.handshake-timeout", 200);
            URI uri = URI.create("ws://127.0.0.1:" + silent.getLocalPort() + "/");
            var client = new Client();

            var late = assertThrows(IOException.class, () -> container.connectToServer(client, config, uri));

            assertTrue(late.getMessage().contains("200 ms"), late::getMessage);
        }
    }

    // ---------------------------------------------------------------- the life of the application

    /** Until its listeners have run, the server does not answer: the Javadoc asks for this exception. */
    @Test
    void noConnectionDuringTheDeployment() throws Exception {
        try (var _ = WebSocketTestServer.start(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                ServerContainer deploying = containerOf(event.getServletContext());
                var client = new Client();
                URI greeter = uri("/greeter");
                Events.add(assertThrows(IllegalStateException.class,
                        () -> deploying.connectToServer(client, PLAIN, greeter)));
            }
        })) {
            assertInstanceOf(IllegalStateException.class, Events.next());
        }
    }

    @Test
    void anOnOpenThatFailsClosesTheSession() throws Exception {
        var failure = new IllegalStateException("not ready");
        var client = new Client() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                throw failure;
            }
        };

        Session session = container.connectToServer(client, PLAIN, uri("/greeter"));

        assertSame(failure, client.next());
        assertFalse(session.isOpen());
        assertEquals("server closed 1011", Events.next());
    }

    /** The undeploy says 1001 to the server, and 1006 to the endpoint (Jakarta WebSocket 2.2 section 2.1.5). */
    @Test
    void theUndeployClosesTheConnectionsOfTheApplication() throws Exception {
        var client = new Client();
        try (var other = WebSocketTestServer.start(new ServletContextListener() {
        })) {
            containerOf(other.context()).connectToServer(client, PLAIN, uri("/greeter"));
            assertEquals("welcome", client.next());
        }

        assertEquals(CloseCodes.CLOSED_ABNORMALLY, ((CloseReason) client.next()).getCloseCode());
        assertEquals("server closed 1001", Events.next());
    }
}
