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
package io.vidocq.jakartaee.foy.websocket;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.Decoder;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpointConfig;

import java.lang.reflect.Proxy;
import java.security.Principal;
import java.util.concurrent.atomic.AtomicBoolean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Sessions opened on a {@link FakePeer}, as the handshake and the transport open them. */
final class TestSessions {

    /** The local address of the handshake request. */
    static final String LOCAL_ADDR = "198.51.100.1";
    static final int LOCAL_PORT = 8080;

    private TestSessions() {
    }

    /** A session of {@code endpoint} on a new container, not opened yet. */
    static FoySession session(Endpoint endpoint) {
        return session(new FoyServerContainer(OriginPolicy.parse(null), null), endpoint);
    }

    /** A session of {@code endpoint} with these encoders and decoders, not opened yet. */
    static FoySession session(Endpoint endpoint, List<Class<?>> encoders, List<Class<?>> decoders) {
        ServerEndpointConfig registered = config(endpoint.getClass(), encoders, decoders);
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        return new FoySession(container, new ConnectionConfig(registered), accepted(endpoint, registered),
                opening(container, request()));
    }

    static ServerEndpointConfig config(Class<?> endpoint, List<Class<?>> encoders, List<Class<?>> decoders) {
        var encoderClasses = new ArrayList<Class<? extends Encoder>>();
        encoders.forEach(type -> encoderClasses.add(type.asSubclass(Encoder.class)));
        var decoderClasses = new ArrayList<Class<? extends Decoder>>();
        decoders.forEach(type -> decoderClasses.add(type.asSubclass(Decoder.class)));
        return ServerEndpointConfig.Builder.create(endpoint, "/chat").encoders(encoderClasses)
                .decoders(decoderClasses).build();
    }

    /** A session of {@code endpoint} on {@code container}, not opened yet. */
    static FoySession session(FoyServerContainer container, Endpoint endpoint) {
        return session(container, endpoint, FoySession.CLOSE_ANSWER_WAIT);
    }

    private static FoySession session(FoyServerContainer container, Endpoint endpoint, Duration closeAnswerWait) {
        ServerEndpointConfig registered = ServerEndpointConfig.Builder.create(endpoint.getClass(), "/chat").build();
        return new FoySession(container, new ConnectionConfig(registered), accepted(endpoint, registered),
                opening(container, request()), closeAnswerWait);
    }

    private static OpeningRequest opening(FoyServerContainer container, HttpServletRequest request) {
        return container.opening(new HandshakeRequestImpl(request, Map.of()), Map.of());
    }

    /** What a handshake decides for {@code endpoint}; its coders come from their constructors. */
    private static Accepted accepted(Endpoint endpoint, ServerEndpointConfig config) {
        return new Accepted("", endpoint, coders(config), () -> { });
    }

    /** A session of {@code endpoint}, not opened yet, whose instances {@code destruction} destroys. */
    static FoySession session(Endpoint endpoint, Runnable destruction) {
        ServerEndpointConfig registered = ServerEndpointConfig.Builder.create(endpoint.getClass(), "/chat").build();
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        return new FoySession(container, new ConnectionConfig(registered),
                new Accepted("", endpoint, coders(registered), destruction), opening(container, request()));
    }

    /** New coders of {@code config}. */
    static Coders coders(EndpointConfig config) {
        try {
            return Coders.of(config, TestSessions::create);
        } catch (InstantiationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T create(Class<T> type) throws InstantiationException {
        try {
            return type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw (InstantiationException) new InstantiationException(type.getName()).initCause(e);
        }
    }

    /** A session of {@code endpoint} opened on {@code peer}. */
    static FoySession open(Endpoint endpoint, FakePeer peer) {
        return open(endpoint, peer, FoySession.CLOSE_ANSWER_WAIT);
    }

    /**
     * A session of {@code endpoint} opened on {@code peer}, whose {@code onClose} waits at most
     * {@code closeAnswerWait} for the answer of a close in flight.
     */
    static FoySession open(Endpoint endpoint, FakePeer peer, Duration closeAnswerWait) {
        FoySession session = session(new FoyServerContainer(OriginPolicy.parse(null), null), endpoint, closeAnswerWait);
        session.onOpen(peer);
        return session;
    }

    /**
     * Asserts that {@code endpoint} heard one {@code onClose}, for a close the container initiated: 1006 with
     * {@code reason}, whatever the code on the wire (Jakarta WebSocket 2.2 section 2.1.5).
     */
    static void assertClosedByTheContainer(Recorder endpoint, String reason) {
        assertEquals(1, endpoint.closes.size(), endpoint.closes::toString);
        CloseReason heard = endpoint.closes.getFirst();
        assertEquals(CloseCodes.CLOSED_ABNORMALLY, heard.getCloseCode(), heard::toString);
        assertEquals(reason, heard.getReasonPhrase());
    }

    /** Asserts that {@code endpoint} heard one {@code onClose}, the 1009 with {@code reason} the peer read. */
    static void assertClosedForAMessageTooBig(Recorder endpoint, String reason) {
        assertEquals(1, endpoint.closes.size(), endpoint.closes::toString);
        CloseReason heard = endpoint.closes.getFirst();
        assertEquals(CloseCodes.TOO_BIG, heard.getCloseCode(), heard::toString);
        assertEquals(reason, heard.getReasonPhrase());
    }

    /**
     * A session of {@code endpoint} on {@code container}, not opened yet, whose handshake ran as {@code user} under a
     * FORM login that {@code httpSession} holds.
     */
    static FoySession authenticated(FoyServerContainer container, Endpoint endpoint, String user,
                                    HttpSession httpSession) {
        ServerEndpointConfig registered = ServerEndpointConfig.Builder.create(endpoint.getClass(), "/chat").build();
        HttpServletRequest anonymous = request();
        Principal principal = () -> user;
        var request = (HttpServletRequest) Proxy.newProxyInstance(TestSessions.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getUserPrincipal" -> principal;
                    case "getAuthType" -> HttpServletRequest.FORM_AUTH;
                    case "getSession" -> httpSession;
                    default -> m.invoke(anonymous, args);
                });
        return new FoySession(container, new ConnectionConfig(registered), accepted(endpoint, registered),
                opening(container, request), FoySession.CLOSE_ANSWER_WAIT);
    }

    /** An HTTP session named {@code id}, valid until {@code valid} reads {@code false}. */
    static HttpSession httpSession(String id, AtomicBoolean valid) {
        return (HttpSession) Proxy.newProxyInstance(TestSessions.class.getClassLoader(),
                new Class<?>[] {HttpSession.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getId" -> id;
                    case "getCreationTime" -> {
                        if (!valid.get()) {
                            throw new IllegalStateException("session invalidated");
                        }
                        yield 0L;
                    }
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    /** A handshake request answering only the methods the handshake and the session read. */
    private static HttpServletRequest request() {
        return (HttpServletRequest) Proxy.newProxyInstance(TestSessions.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getHeaderNames" -> Collections.enumeration(List.of("Host"));
                    case "getHeaders" -> Collections.enumeration(List.of("example.com"));
                    case "getHeader" -> "Host".equalsIgnoreCase((String) args[0]) ? "example.com" : null;
                    case "getRequestURI", "getServletPath" -> "/chat";
                    case "getContextPath" -> "";
                    case "isSecure" -> false;
                    case "getParameterMap" -> Map.of();
                    case "getLocalAddr" -> LOCAL_ADDR;
                    case "getLocalPort" -> LOCAL_PORT;
                    case "getQueryString", "getUserPrincipal", "getPathInfo" -> null;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    /** An endpoint that records its events; {@link #onOpen} runs the action a test gives. */
    static final class Recorder extends Endpoint {
        final List<CloseReason> closes = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final CountDownLatch closed = new CountDownLatch(1);
        final CountDownLatch failed = new CountDownLatch(1);
        private final Consumer<Session> atOpen;
        volatile EndpointConfig config;

        Recorder() {
            this(session -> { });
        }

        Recorder(Consumer<Session> atOpen) {
            this.atOpen = atOpen;
        }

        @Override
        public void onOpen(Session session, EndpointConfig endpointConfig) {
            config = endpointConfig;
            atOpen.accept(session);
        }

        @Override
        public void onClose(Session session, CloseReason closeReason) {
            closes.add(closeReason);
            closed.countDown();
        }

        @Override
        public void onError(Session session, Throwable thr) {
            errors.add(thr);
            failed.countDown();
        }
    }
}
