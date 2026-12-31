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
import jakarta.servlet.ServletException;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The container {@code ContainerProvider} gives, in an application and out of one (WEBSOCKET.md section 10.5). */
@Timeout(60)
class PlainJvmClientTest {

    /** Says one word to each client. */
    public static final class Greeter extends Endpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            var _ = session.getAsyncRemote().sendText("welcome");
        }
    }

    /** Tells what it hears. */
    public static final class Client extends Endpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            session.addMessageHandler(String.class, Events::add);
        }
    }

    private static final String ANNOTATED = """
            package app;
            import io.vidocq.jakartaee.foy.websocket.it.Events;
            import jakarta.websocket.*;
            @ClientEndpoint
            public class Annotated {
                @OnMessage public void message(String m) { Events.add("annotated " + m); }
            }
            """;

    @TempDir Path tmp;

    private final ClassLoader testLoader = Thread.currentThread().getContextClassLoader();
    private CompiledApplication application;
    private WebSocketTestServer server;

    @BeforeEach
    void create() {
        Events.clear();
        application = new CompiledApplication(tmp);
    }

    @AfterEach
    void stop() throws Exception {
        Thread.currentThread().setContextClassLoader(testLoader);
        if (server != null) {
            server.close();
        }
        application.close();
    }

    private static ServerContainer containerOf(ServletContext context) {
        return (ServerContainer) context.getAttribute(ServerContainer.class.getName());
    }

    private static ServletContextListener greeter() {
        return new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                try {
                    containerOf(event.getServletContext())
                            .addEndpoint(ServerEndpointConfig.Builder.create(Greeter.class, "/greeter").build());
                } catch (DeploymentException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    /** Serves an application of its own loader, so that the tests' one has none. */
    private void serve(SSLContext tls) throws Exception {
        application.archiveWithoutProcessor(Map.of("other.Nothing", "package other; public class Nothing {}"));
        server = WebSocketTestServer.builder(greeter()).classLoader(application.loader()).tls(tls).start();
    }

    @Test
    void aProgrammaticClientNeedsNoApplication() throws Exception {
        serve(null);
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();

        assertFalse(container instanceof ServerContainer);
        assertNotSame(container, ContainerProvider.getWebSocketContainer());
        try (Session session = container.connectToServer(Client.class,
                ClientEndpointConfig.Builder.create().build(), server.uri("ws", "/greeter"))) {
            assertEquals("welcome", Events.next());
            assertSame(container, session.getContainer());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAnnotatedClientNeedsNoApplication(boolean processor) throws Exception {
        serve(null);
        try (var client = new CompiledApplication(tmp.resolve("client"))) {
            var sources = Map.of("app.Annotated", ANNOTATED);
            Class<?> type = (processor ? client.archive(sources) : client.archiveWithoutProcessor(sources))
                    .type("app.Annotated");
            Thread.currentThread().setContextClassLoader(type.getClassLoader());

            try (Session session = ContainerProvider.getWebSocketContainer()
                    .connectToServer(type, server.uri("ws", "/greeter"))) {
                assertEquals("annotated welcome", Events.next());
                assertEquals(1, session.getOpenSessions().size());
            }
        }
    }

    @Test
    void anApplicationGetsItsOwnContainerUntilItsUndeploy() throws Exception {
        application.archiveWithoutProcessor(Map.of("other.Nothing", "package other; public class Nothing {}"));
        var duringTheDeployment = new AtomicReference<WebSocketContainer>();
        var duringTheUndeploy = new AtomicReference<WebSocketContainer>();
        server = WebSocketTestServer.builder(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                duringTheDeployment.set(ContainerProvider.getWebSocketContainer());
            }

            @Override
            public void contextDestroyed(ServletContextEvent event) {
                duringTheUndeploy.set(ContainerProvider.getWebSocketContainer());
            }
        }).classLoader(application.loader()).start();
        ServerContainer container = containerOf(server.context());
        Thread.currentThread().setContextClassLoader(application.loader());

        assertSame(container, duringTheDeployment.get());
        assertSame(container, ContainerProvider.getWebSocketContainer());
        server.close();
        assertSame(container, duringTheUndeploy.get());
        assertFalse(ContainerProvider.getWebSocketContainer() instanceof ServerContainer);
    }

    @Test
    void aFailedDeploymentLeavesNoContainer() throws Exception {
        application.archiveWithoutProcessor(Map.of("other.Nothing", "package other; public class Nothing {}"));
        var failing = WebSocketTestServer.builder(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                throw new IllegalStateException("on purpose");
            }
        }).classLoader(application.loader());

        assertThrows(ServletException.class, failing::start);

        Thread.currentThread().setContextClassLoader(application.loader());
        assertFalse(ContainerProvider.getWebSocketContainer() instanceof ServerContainer);
    }

    // ---------------------------------------------------------------- TLS

    @Test
    void aWssConnectionChecksTheCertificateAndTheHostName() throws Exception {
        KeyStore keys = selfSigned();
        serve(context(keys));
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        var trusting = ClientEndpointConfig.Builder.create().sslContext(context(keys)).build();
        var untrusting = ClientEndpointConfig.Builder.create().build();
        URI right = server.uri("wss", "/greeter");
        URI wrongName = URI.create("wss://localhost:" + server.port() + "/greeter");
        var client = new Client();

        try (Session session = container.connectToServer(client, trusting, right)) {
            assertEquals("welcome", Events.next());
            assertEquals(true, session.isSecure());
        }
        assertInstanceOf(SSLException.class, rootOf(
                assertThrows(IOException.class, () -> container.connectToServer(client, untrusting, right))));
        assertInstanceOf(SSLException.class, rootOf(
                assertThrows(IOException.class, () -> container.connectToServer(client, trusting, wrongName))));
    }

    /** The {@link SSLException} in the causes of {@code failure}, or {@code failure}. */
    private static Throwable rootOf(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return cause;
            }
        }
        return failure;
    }

    /** A key whose certificate names 127.0.0.1, and not localhost. */
    private KeyStore selfSigned() throws Exception {
        Path file = tmp.resolve("keys.p12");
        Process keytool = new ProcessBuilder("keytool", "-genkeypair", "-alias", "foy", "-keyalg", "EC",
                "-validity", "1", "-dname", "CN=foy", "-storetype", "PKCS12", "-keystore", file.toString(),
                "-storepass", "changeit", "-ext", "san=ip:127.0.0.1").inheritIO().start();
        assertEquals(0, keytool.waitFor());
        var keys = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(file)) {
            keys.load(in, "changeit".toCharArray());
        }
        return keys;
    }

    /** Presents the key of {@code keys} and trusts its certificate. */
    private static SSLContext context(KeyStore keys) throws Exception {
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, "changeit".toCharArray());
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        var context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), trust.getTrustManagers(), null);
        return context;
    }
}
