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

import jakarta.servlet.ServletContextListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The calls of an annotated endpoint, compiled with Foy's processor, on a real Foy and Chappe (WEBSOCKET.md section
 * 9.6).
 */
@Timeout(60)
@ParameterizedClass
@EnumSource(AnnotatedEndpointEndToEndTest.CompiledBy.class)
class AnnotatedEndpointEndToEndTest {

    private static final String LOGGER = "io.vidocq.jakartaee.foy.websocket.AnnotatedEndpointAdapter";

    /** How the application is compiled: its endpoints behave the same (WEBSOCKET.md section 9.4). */
    enum CompiledBy { FOY_PROCESSOR, THE_COMPILER_ALONE }

    @Parameter CompiledBy compiledBy;

    @TempDir Path tmp;

    private CompiledApplication application;
    private WebSocketTestServer server;

    @BeforeEach
    void reset() {
        Events.clear();
    }

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            server.close();
        }
        if (application != null) {
            application.close();
        }
    }

    // ---------------------------------------------------------------- the life of a connection

    @Test
    void eachMethodIsCalledWithWhatItAsksFor() throws Exception {
        start("/chat/{room}", """
                @OnOpen public void open(Session s, EndpointConfig c, @PathParam("room") String room) {
                    Events.add("open " + room + " " + s.isOpen() + " " + (c != null));
                }
                @OnMessage public String text(@PathParam("room") String room, String m, Session s) {
                    return room + ": " + m;
                }
                @OnClose public void close(CloseReason r, @PathParam("room") String room) {
                    Events.add("close " + room + " " + r.getCloseCode().getCode() + " " + r.getReasonPhrase());
                }
                """);

        TestClient client = connect("/chat/blue");
        assertEquals("open blue true true", Events.next());
        assertEquals("blue: hello", client.text("hello").next());
        client.close();
        assertEquals("close blue 1000 bye", Events.next());
    }

    @Test
    void eachConnectionHasItsInstance() throws Exception {
        start("/count", """
                private int count;
                @OnMessage public int text(String m) { return ++count; }
                """);

        TestClient one = connect("/count");
        assertEquals("1", one.text("x").next());
        assertEquals("2", one.text("x").next());
        assertEquals("1", connect("/count").text("x").next());
    }

    @Test
    void theSubprotocolAndTheConfiguratorOfTheAnnotationAreUsed() throws Exception {
        application = new CompiledApplication(tmp);
        compile(Map.of("app.E", """
                package app;
                import io.vidocq.jakartaee.foy.websocket.it.Events;
                import jakarta.websocket.*;
                import jakarta.websocket.server.*;
                @ServerEndpoint(value = "/e", subprotocols = {"v2", "v1"}, configurator = E.Own.class)
                public class E {
                    private final String from;
                    public E() { this("the constructor"); }
                    E(String from) { this.from = from; }
                    public static class Own extends ServerEndpointConfig.Configurator {
                        public Own() { Events.add("configurator"); }
                        @Override public <T> T getEndpointInstance(Class<T> type) {
                            return type.cast(new E("the configurator"));
                        }
                    }
                    @OnMessage public String text(String m, Session s) {
                        return from + " " + s.getNegotiatedSubprotocol();
                    }
                }
                """));
        server = serve();

        assertEquals("the configurator v1", TestClient.connect(server.uri("ws", "/e"), "v1").text("x").next());
        assertEquals("the configurator v2", TestClient.connect(server.uri("ws", "/e"), "v2").text("x").next());
        assertEquals("configurator", Events.next());
        assertTrue(Events.isEmpty(), "one configurator for all the connections");
    }

    // ---------------------------------------------------------------- messages

    @Test
    void aPrimitiveIsBuiltFromTheText() throws Exception {
        start("/sum/{n}", """
                private int sum;
                @OnMessage public long text(@PathParam("n") int n, int m) { sum += m; return sum * (long) n; }
                """);

        TestClient client = connect("/sum/10");
        assertEquals("20", client.text("2").next());
        assertEquals("50", client.text("3").next());
    }

    @Test
    void aBoxedCharacterAndABooleanAreBuiltFromTheText() throws Exception {
        start("/char", "@OnMessage public Character text(Character m) { return Character.toUpperCase(m); }");
        assertEquals("A", connect("/char").text("a").next());
        stop();
        server = null;

        start("/bool", "@OnMessage public boolean text(boolean m) { return !m; }");
        assertEquals("false", connect("/bool").text("true").next());
    }

    /** As {@code Boolean.valueOf(null)}: two tests of the TCK count on it (BUG-20261229-62). */
    @Test
    void anUnknownPathParameterIsFalseForABooleanAndNullForTheOthers() throws Exception {
        start("/unknown/{n}", """
                @OnMessage public String text(@PathParam("{n}") Boolean b, @PathParam("{n}") Integer i,
                        @PathParam("{n}") String s, String m) { return b + " " + i + " " + s; }
                """);

        assertEquals("false null null", connect("/unknown/true").text("x").next());
    }

    @Test
    void aTextThatIsNotTheNumberReachesOnErrorAndTheSessionStaysOpen() throws Exception {
        start("/n", """
                @OnMessage public int text(int m) { return m + 1; }
                @OnError public void error(Throwable t) { Events.add(t); }
                """);

        TestClient client = connect("/n").text("secret");
        var error = (jakarta.websocket.DecodeException) Events.next();
        assertEquals("secret", error.getText());
        assertFalse(printed(error).contains("secret"), () -> "a log line may hold it: " + printed(error));
        assertEquals("2", client.text("1").next(), "still open");
    }

    @Test
    void aTextABinaryMessageAndAPongReachTheirMethods() throws Exception {
        start("/all", """
                @OnMessage public String text(java.io.Reader m) throws java.io.IOException {
                    return "text " + (char) m.read();
                }
                @OnMessage public java.nio.ByteBuffer binary(byte[] m) { return java.nio.ByteBuffer.wrap(m); }
                @OnMessage public void pong(PongMessage m) { Events.add("pong " + m.getApplicationData().get()); }
                """);

        TestClient client = connect("/all");
        assertEquals("text h", client.text("hello").next());
        assertEquals("bin:raw", client.binary("raw").next());
        client.socket().sendPong(java.nio.ByteBuffer.wrap(new byte[] {7})).join();
        assertEquals("pong 7", Events.next());
    }

    @Test
    void aMethodOfThePartsGetsTheWholeMessageAsItsLastPart() throws Exception {
        start("/parts", "@OnMessage public String text(boolean last, String m) { return m + \" \" + last; }");

        assertEquals("hello true", connect("/parts").text("hello").next());
    }

    /** A frame is a part, on the wire and for the method; its limit is for whole messages (the Javadoc). */
    @Test
    void aMethodOfThePartsGetsEachFrame() throws Exception {
        start("/frames", "@OnMessage(maxMessageSize = 2) public String binary(byte[] m, boolean last) "
                + "{ return m.length + \" \" + last; }");
        TestClient client = connect("/frames");

        client.socket().sendBinary(java.nio.ByteBuffer.allocate(5), false).join();
        assertEquals("5 false", client.next(), "before the message ends");
        client.socket().sendBinary(java.nio.ByteBuffer.allocate(3), true).join();
        assertEquals("3 true", client.next());
    }

    @Test
    void theLimitOfAMethodOfThePartsLetsLargerPartsIn() throws Exception {
        start("/large", "@OnMessage(maxMessageSize = 200000) public int text(String m, boolean last, Session s) "
                + "{ return s.getMaxTextMessageBufferSize(); }");

        assertEquals("200000", connect("/large").text("x").next());
    }

    @Test
    void anObjectGoesThroughTheDecoderAndTheEncoder() throws Exception {
        start("value = \"/mirror\", encoders = E.Text.class, decoders = E.Text.class", """
                public record Point(int x, int y) {}
                public static class Text implements Encoder.Text<Point>, Decoder.Text<Point> {
                    public String encode(Point p) { return p.x() + "," + p.y(); }
                    public Point decode(String s) {
                        String[] parts = s.split(",");
                        return new Point(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
                    }
                    public boolean willDecode(String s) { return s.contains(","); }
                    public void init(EndpointConfig c) {}
                    public void destroy() {}
                }
                @OnMessage public Point text(Point p) { return new Point(p.y(), p.x()); }
                @OnError public void error(Throwable t) { Events.add(t.getClass().getSimpleName()); }
                """);

        TestClient client = connect("/mirror");
        assertEquals("2,1", client.text("1,2").next());
        client.text("no comma");
        assertEquals("DecodeException", Events.next());
        assertEquals("4,3", client.text("3,4").next(), "still open");
    }

    @Test
    void aMessageLargerThanTheMethodTakesClosesTheSession() throws Exception {
        start("/small", "@OnMessage(maxMessageSize = 5) public String text(String m) { return m; }");

        TestClient client = connect("/small");
        assertEquals("12345", client.text("12345").next());
        assertEquals("close:1009", client.text("123456").next());
    }

    @Test
    void aMethodMayTakeLargerMessagesThanTheDefault() throws Exception {
        start("/large", "@OnMessage(maxMessageSize = 200000) public int binary(byte[] m) { return m.length; }");

        assertEquals("150000", connect("/large").binary("x".repeat(150_000)).next());
    }

    @Test
    void nothingIsSentForNullNorOnceTheMethodClosedTheSession() throws Exception {
        start("/quiet", """
                @OnMessage public String text(String m, Session s) throws java.io.IOException {
                    if (m.equals("close")) { s.close(); return "too late"; }
                    return m.equals("null") ? null : m;
                }
                @OnError public void error(Throwable t) { Events.add(t); }
                """);

        TestClient client = connect("/quiet").text("null");
        assertEquals("next", client.text("next").next());
        assertEquals("close:1000", client.text("close").next());
        assertTrue(Events.isEmpty());
    }

    // ---------------------------------------------------------------- errors

    @Test
    void whatAMethodThrowsReachesOnErrorAsItIs() throws Exception {
        start("/boom/{id}", """
                @OnMessage public void text(String m) throws Exception { throw new java.io.IOException(m); }
                @OnError public void error(@PathParam("id") long id, Session s, Throwable t) {
                    Events.add(id + " " + s.isOpen() + " " + t);
                }
                @OnClose public void close() { throw new IllegalStateException("at the close"); }
                """);

        TestClient client = connect("/boom/42").text("one").text("two");
        assertEquals("42 true java.io.IOException: one", Events.next());
        assertEquals("42 true java.io.IOException: two", Events.next());
        client.close();
        assertEquals("42 true java.lang.IllegalStateException: at the close", Events.next());
    }

    @Test
    void anEncoderThatFailsReachesOnError() throws Exception {
        start("value = \"/enc\", encoders = E.Broken.class", """
                public record Point(int x) {}
                public static class Broken implements Encoder.Text<Point> {
                    public String encode(Point p) throws EncodeException { throw new EncodeException(p, "cannot"); }
                }
                @OnMessage public Point text(String m) { return new Point(1); }
                @OnError public void error(Throwable t) { Events.add(t.toString()); }
                """);

        connect("/enc").text("x");
        assertEquals("jakarta.websocket.EncodeException: cannot", Events.next());
    }

    @Test
    void anOpeningThatFailsIsReportedThenTheSessionCloses() throws Exception {
        start("/open/{n}", """
                @OnOpen public void open(@PathParam("n") int n) throws Exception { throw new Exception("n=" + n); }
                @OnError public void error(Throwable t) { Events.add(t.toString()); }
                """);

        assertEquals("close:1011", connect("/open/1").next());
        assertEquals("java.lang.Exception: n=1", Events.next());

        assertEquals("close:1011", connect("/open/secret").next());
        String error = (String) Events.next();
        assertTrue(error.startsWith("jakarta.websocket.DecodeException"), error);
        assertTrue(error.contains("'n'") && !error.contains("secret"), error);
    }

    @Test
    void anErrorNoMethodTakesIsLoggedOnceAMinute() throws Exception {
        start("/silent/{id}", """
                @OnMessage public int text(int m) { return m; }
                """);

        try (LogLines log = new LogLines(LOGGER, Level.WARNING)) {
            TestClient client = connect("/silent/private").text("secret").text("secret");
            assertEquals("1", client.text("1").next());

            List<String> warnings = log.messages();
            assertEquals(1, warnings.size(), warnings::toString);
            assertTrue(warnings.getFirst().contains("app.E"), warnings::toString);
            assertFalse(warnings.getFirst().contains("secret") || warnings.getFirst().contains("private"),
                    warnings::toString);
        }
    }

    @Test
    void anErrorMethodThatFailsIsLogged() throws Exception {
        start("/worse", """
                @OnMessage public int text(String m) { throw new IllegalStateException("first"); }
                @OnError public void error(Throwable t) { throw new IllegalArgumentException("second"); }
                """);

        try (LogLines log = new LogLines(LOGGER, Level.WARNING)) {
            TestClient client = connect("/worse").text("x");
            client.close();
            assertEquals("close:1000", client.next());

            assertEquals(1, log.messages().size(), () -> log.messages().toString());
            assertTrue(log.messages().getFirst().contains("app.E.error"), () -> log.messages().toString());
        }
    }

    // ---------------------------------------------------------------- helpers

    private void compile(Map<String, String> sources) throws Exception {
        if (compiledBy == CompiledBy.FOY_PROCESSOR) {
            application.archive(sources);
        } else {
            application.archiveWithoutProcessor(sources);
        }
    }

    private WebSocketTestServer serve() throws Exception {
        var builder = WebSocketTestServer.builder(new ServletContextListener() { }).classLoader(application.loader());
        application.archives().forEach(builder::applicationRoot);
        return builder.start();
    }

    private void start(String annotation, String members) throws Exception {
        String elements = annotation.contains("=") ? annotation : "\"" + annotation + "\"";
        application = new CompiledApplication(tmp.resolve("app" + System.nanoTime()));
        compile(Map.of("app.E", """
                package app;
                import io.vidocq.jakartaee.foy.websocket.it.Events;
                import jakarta.websocket.*;
                import jakarta.websocket.server.*;
                @ServerEndpoint(%s)
                public class E {
                %s
                }
                """.formatted(elements, members)));
        server = serve();
    }

    private TestClient connect(String path) throws Exception {
        return TestClient.connect(server.uri("ws", path));
    }

    /** Everything a log would print of {@code error}. */
    private static String printed(Throwable error) {
        var text = new StringBuilder();
        Set<Throwable> seen = new HashSet<>();
        for (Throwable t = error; t != null && seen.add(t); t = t.getCause()) {
            text.append(t).append('\n');
        }
        return text.toString();
    }
}
