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
import jakarta.websocket.CloseReason;
import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The encoders and the decoders of a programmatic endpoint on a real Foy and Chappe, with the JDK client
 * (WEBSOCKET.md section 9.7).
 */
@Timeout(60)
class CodersEndToEndTest {

    private static final long WAIT = 5;
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    static final BlockingQueue<Throwable> ERRORS = new LinkedBlockingQueue<>();
    /** The life of the coders and of the endpoint, in the order it ran. */
    static final List<String> LIFECYCLE = new CopyOnWriteArrayList<>();
    /** Holds one element once the last coder is destroyed. */
    static final BlockingQueue<String> DESTROYED = new LinkedBlockingQueue<>();

    private WebSocketTestServer server;

    @BeforeEach
    void reset() {
        ERRORS.clear();
        LIFECYCLE.clear();
        DESTROYED.clear();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    // ---------------------------------------------------------------- the application

    /** A type of the application: {@code x,y} on the wire. */
    public record Point(int x, int y) {
    }

    public static final class PointEncoder implements Encoder.Text<Point> {
        @Override
        public void init(EndpointConfig config) {
            LIFECYCLE.add("encoder init");
        }

        @Override
        public String encode(Point point) {
            return point.x() + "," + point.y();
        }

        @Override
        public void destroy() {
            LIFECYCLE.add("encoder destroy");
        }
    }

    /** Leaves alone a text without a comma, and refuses one whose numbers do not parse. */
    public static final class PointDecoder implements Decoder.Text<Point> {
        @Override
        public void init(EndpointConfig config) {
            LIFECYCLE.add("decoder init");
        }

        @Override
        public boolean willDecode(String text) {
            return text.contains(",");
        }

        @Override
        public Point decode(String text) throws DecodeException {
            String[] parts = text.split(",", 2);
            try {
                return new Point(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
            } catch (NumberFormatException e) {
                throw new DecodeException(text, "not a point", e);
            }
        }

        @Override
        public void destroy() {
            LIFECYCLE.add("decoder destroy");
            DESTROYED.add("decoder");
        }
    }

    /** Answers each point with its mirror, through the blocking remote then the asynchronous one. */
    public static final class PointEndpoint extends Endpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            LIFECYCLE.add("onOpen");
            session.addMessageHandler(Point.class, point -> {
                var mirror = new Point(point.y(), point.x());
                try {
                    session.getBasicRemote().sendObject(mirror);
                } catch (IOException | EncodeException e) {
                    ERRORS.add(e);
                }
                session.getAsyncRemote().sendObject(mirror, result -> {
                    if (!result.isOK()) {
                        ERRORS.add(result.getException());
                    }
                });
            });
        }

        @Override
        public void onError(Session session, Throwable error) {
            ERRORS.add(error);
        }

        @Override
        public void onClose(Session session, CloseReason closeReason) {
            LIFECYCLE.add("onClose");
        }
    }

    /** A decoder that no component factory can create. */
    public static final class BrokenDecoder implements Decoder.Text<Point> {
        public BrokenDecoder() {
            throw new IllegalStateException("no such luck");
        }

        @Override
        public boolean willDecode(String text) {
            return true;
        }

        @Override
        public Point decode(String text) {
            return new Point(0, 0);
        }
    }

    /** An encoder whose class file gives no type. */
    @SuppressWarnings("rawtypes")
    public static final class RawEncoder implements Encoder.Text {
        @Override
        public String encode(Object object) {
            return String.valueOf(object);
        }
    }

    // ---------------------------------------------------------------- tests

    @Test
    void anObjectOfTheApplicationGoesBothWays() throws Exception {
        start(List.of(PointEncoder.class), List.of(PointDecoder.class));
        var client = new Client();
        WebSocket ws = client.connect();

        ws.sendText("1,2", true).get(WAIT, SECONDS);

        assertEquals("2,1", client.next(), "the blocking remote");
        assertEquals("2,1", client.next(), "the asynchronous remote");
        assertTrue(ERRORS.isEmpty(), ERRORS::toString);
    }

    @Test
    void aMessageNoDecoderTakesReachesOnErrorAndTheSessionStaysOpen() throws Exception {
        start(List.of(PointEncoder.class), List.of(PointDecoder.class));
        var client = new Client();
        WebSocket ws = client.connect();

        ws.sendText("no comma", true).get(WAIT, SECONDS);
        var refused = assertInstanceOf(DecodeException.class, ERRORS.poll(WAIT, SECONDS));
        assertEquals("no comma", refused.getText());
        assertTrue(!refused.getMessage().contains("no comma"), "a log line may hold it: " + refused.getMessage());

        ws.sendText("a,b", true).get(WAIT, SECONDS);
        assertEquals("not a point", assertInstanceOf(DecodeException.class, ERRORS.poll(WAIT, SECONDS)).getMessage());

        ws.sendText("3,4", true).get(WAIT, SECONDS);
        assertEquals("4,3", client.next(), "the session is still open");
    }

    @Test
    void theCodersLiveFromBeforeOnOpenToAfterOnClose() throws Exception {
        start(List.of(PointEncoder.class), List.of(PointDecoder.class));
        WebSocket ws = new Client().connect();

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(WAIT, SECONDS);

        assertNotNull(DESTROYED.poll(WAIT, SECONDS), "never destroyed: " + LIFECYCLE);
        assertEquals(List.of("encoder init", "decoder init", "onOpen", "onClose", "encoder destroy", "decoder destroy"),
                List.copyOf(LIFECYCLE));
    }

    @Test
    void aCoderThatCannotBeCreatedRefusesTheHandshake() throws Exception {
        start(List.of(), List.of(BrokenDecoder.class));
        var client = new Client();

        var thrown = assertThrows(ExecutionException.class, client::connect);

        assertEquals(500, assertInstanceOf(WebSocketHandshakeException.class, thrown.getCause())
                .getResponse().statusCode());
    }

    @Test
    void aCoderWithoutATypeStopsTheDeployment() {
        var thrown = assertThrows(Exception.class, () -> start(List.of(RawEncoder.class), List.of()));

        Throwable refusal = thrown;
        while (refusal != null && !(refusal instanceof DeploymentException)) {
            refusal = refusal.getCause();
        }
        assertNotNull(refusal, () -> "not a DeploymentException: " + thrown);
        assertTrue(refusal.getMessage().contains(RawEncoder.class.getName()), refusal.getMessage());
    }

    // ---------------------------------------------------------------- helpers

    private void start(List<Class<? extends Encoder>> encoders, List<Class<? extends Decoder>> decoders)
            throws Exception {
        server = WebSocketTestServer.start(new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                var container = (ServerContainer) event.getServletContext()
                        .getAttribute(ServerContainer.class.getName());
                try {
                    container.addEndpoint(ServerEndpointConfig.Builder.create(PointEndpoint.class, "/points")
                            .encoders(encoders).decoders(decoders).build());
                } catch (DeploymentException e) {
                    throw new IllegalStateException(e);
                }
            }
        });
    }

    /** A JDK client that keeps the messages it receives, a binary one as UTF-8 text. */
    private final class Client implements WebSocket.Listener {
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

        WebSocket connect() throws Exception {
            return HTTP.newWebSocketBuilder().buildAsync(server.uri("ws", "/points"), this).get(WAIT, SECONDS);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            messages.add(data.toString());
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            messages.add(StandardCharsets.UTF_8.decode(data).toString());
            webSocket.request(1);
            return null;
        }

        String next() throws InterruptedException {
            String message = messages.poll(WAIT, SECONDS);
            assertNotNull(message, () -> "no message within " + WAIT + " s, errors: " + ERRORS);
            return message;
        }
    }
}
