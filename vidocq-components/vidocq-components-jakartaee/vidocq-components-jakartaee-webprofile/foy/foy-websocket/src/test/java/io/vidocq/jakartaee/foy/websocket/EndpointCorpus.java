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

import java.util.List;
import java.util.Map;

/**
 * Annotated endpoints, valid and invalid, with what a reader of their annotations must say of each: one corpus for
 * the source reader and for the class-file one (WEBSOCKET.md section 9.4).
 */
final class EndpointCorpus {

    /**
     * An endpoint {@code a.E} the container deploys.
     *
     * @param name    what it shows
     * @param source  the source of {@code a.E}
     * @param methods its methods, as {@link EndpointReadersTest} renders a descriptor
     */
    record Valid(String name, String source, List<String> methods) {
        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * An endpoint {@code a.E} nothing deploys.
     *
     * @param name    what is wrong
     * @param source  the source of {@code a.E}
     * @param message what the refusal says, among others
     */
    record Invalid(String name, String source, String message) {
        @Override
        public String toString() {
            return name;
        }
    }

    /** The other types of the application, compiled with each endpoint. */
    static final Map<String, String> TYPES = Map.of(
            "a.Point", "package a; public record Point(int x, int y) {}",
            "a.Point3", "package a; public class Point3 { public static class Deep extends Point3 {} }",
            "a.PointText", """
                    package a;
                    import jakarta.websocket.*;
                    public class PointText implements Encoder.Text<Point>, Decoder.Text<Point> {
                        public String encode(Point p) { return p.x() + "," + p.y(); }
                        public Point decode(String s) { return new Point(0, 0); }
                        public boolean willDecode(String s) { return true; }
                        public void init(EndpointConfig c) {}
                        public void destroy() {}
                    }
                    """,
            "a.PointBinary", """
                    package a;
                    import jakarta.websocket.*;
                    public class PointBinary extends Base<Point> {
                        public Point decode(java.nio.ByteBuffer b) { return new Point(0, 0); }
                    }
                    abstract class Base<T> implements Decoder.Binary<T> {
                        public boolean willDecode(java.nio.ByteBuffer b) { return true; }
                    }
                    """,
            "a.IntegerText", """
                    package a;
                    import jakarta.websocket.*;
                    public class IntegerText implements Decoder.TextStream<Integer> {
                        public Integer decode(java.io.Reader r) { return 1; }
                    }
                    """,
            "a.Point3Text", """
                    package a;
                    import jakarta.websocket.*;
                    public class Point3Text implements Encoder.Text<Point3> {
                        public String encode(Point3 p) { return ""; }
                    }
                    """,
            "a.RawText", """
                    package a;
                    import jakarta.websocket.*;
                    @SuppressWarnings("rawtypes")
                    public class RawText implements Encoder.Text {
                        public String encode(Object o) { return ""; }
                    }
                    """,
            "a.Parent", """
                    package a;
                    import jakarta.websocket.*;
                    public class Parent<T> {
                        @OnMessage public void message(T message) {}
                        @OnOpen public void open(Session session) {}
                        @OnClose public void close() {}
                    }
                    """,
            "b.Hidden", """
                    package b;
                    import jakarta.websocket.*;
                    public class Hidden {
                        @OnOpen protected void open() {}
                    }
                    """);

    static final List<Valid> VALID = List.of(
            new Valid("no method", endpoint("/e", ""), List.of()),
            new Valid("open, close and error with all they take", endpoint("/e/{id}", """
                    @OnOpen public void open(Session s, EndpointConfig c, @PathParam("id") String id) {}
                    @OnClose public void close(CloseReason r, @PathParam("id") long id, Session s) {}
                    @OnError public void error(@PathParam("other") String o, Throwable t, Session s) {}
                    """), List.of(
                    "OPEN open(SESSION Session, CONFIG EndpointConfig, PATH_PARAMETER String id) void",
                    "CLOSE close(CLOSE_REASON CloseReason, PATH_PARAMETER long id, SESSION Session) void",
                    "ERROR error(PATH_PARAMETER String other, THROWABLE Throwable, SESSION Session) void")),
            new Valid("nothing asked for", endpoint("/e", """
                    @OnOpen public void open() {}
                    @OnClose public void close() {}
                    """), List.of("OPEN open() void", "CLOSE close() void")),
            new Valid("one method for text, binary and pong", endpoint("/e", """
                    @OnMessage public String text(String m, Session s) { return m; }
                    @OnMessage(maxMessageSize = 12) public byte[] binary(byte[] m) { return m; }
                    @OnMessage public void pong(PongMessage m) {}
                    """), List.of("MESSAGE text(MESSAGE String, SESSION Session) String",
                    "MESSAGE binary(MESSAGE byte[]) byte[] max 12", "MESSAGE pong(MESSAGE PongMessage) void")),
            new Valid("parts of messages", endpoint("/e", """
                    @OnMessage public void text(String m, boolean last) {}
                    @OnMessage public void binary(boolean last, java.nio.ByteBuffer m) {}
                    """), List.of("MESSAGE text(MESSAGE String, LAST boolean) void",
                    "MESSAGE binary(LAST boolean, MESSAGE ByteBuffer) void")),
            new Valid("streams", endpoint("/e", """
                    @OnMessage public void text(java.io.Reader m) {}
                    @OnMessage public java.nio.ByteBuffer binary(java.io.InputStream m) { return null; }
                    """), List.of("MESSAGE text(MESSAGE Reader) void",
                    "MESSAGE binary(MESSAGE InputStream) ByteBuffer")),
            new Valid("a primitive", endpoint("/e", """
                    @OnMessage public double text(boolean m) { return 1; }
                    """), List.of("MESSAGE text(MESSAGE boolean) double")),
            new Valid("a boxed primitive and a path parameter of the same type", endpoint("/{n}", """
                    @OnMessage public Integer text(@PathParam("n") Integer n, Integer m) { return m; }
                    """), List.of("MESSAGE text(PATH_PARAMETER Integer n, MESSAGE Integer) Integer")),
            new Valid("a boxed primitive no variable gives", endpoint("/e", """
                    @OnOpen public void open(@PathParam("n") Integer n) {}
                    """), List.of("OPEN open(PATH_PARAMETER Integer n) void")),
            new Valid("an object of the application", endpoint("value = \"/e\", encoders = PointText.class, "
                    + "decoders = PointText.class", """
                    @OnMessage public Point text(Point m) { return m; }
                    @OnMessage public void binary(byte[] m) {}
                    """), List.of("MESSAGE text(MESSAGE Point) Point", "MESSAGE binary(MESSAGE byte[]) void")),
            new Valid("a decoder whose superclass has the type", endpoint("value = \"/e\", "
                    + "decoders = PointBinary.class", """
                    @OnMessage public void binary(Point m) {}
                    @OnMessage public void text(String m) {}
                    """), List.of("MESSAGE binary(MESSAGE Point) void", "MESSAGE text(MESSAGE String) void")),
            new Valid("an encoder of the superclass of what is returned", endpoint("value = \"/e\", "
                    + "encoders = Point3Text.class", """
                    @OnMessage public Point3.Deep text(String m) { return null; }
                    """), List.of("MESSAGE text(MESSAGE String) Point3$Deep")),
            new Valid("a decoder of a boxed primitive", endpoint("value = \"/e\", decoders = IntegerText.class", """
                    @OnMessage public void text(int m) {}
                    """), List.of("MESSAGE text(MESSAGE int) void")),
            new Valid("the methods of a superclass, but the one overridden without its annotation", """
                    package a;
                    import jakarta.websocket.*;
                    import jakarta.websocket.server.*;
                    @ServerEndpoint(value = "/e", decoders = PointText.class)
                    public class E extends Parent<Point> {
                        @Override public void open(Session session) {}
                        @Override @OnClose public void close() {}
                    }
                    """, List.of("CLOSE close() void", "MESSAGE message(MESSAGE Point) void")),
            new Valid("a generic method overridden with its annotation", """
                    package a;
                    import jakarta.websocket.*;
                    import jakarta.websocket.server.*;
                    @ServerEndpoint(value = "/e", decoders = PointText.class)
                    public class E extends Parent<Point> {
                        @Override @OnMessage public void message(Point message) {}
                    }
                    """, List.of("MESSAGE message(MESSAGE Point) void", "OPEN open(SESSION Session) void",
                    "CLOSE close() void")),
            new Valid("a generic method overridden without its annotation", """
                    package a;
                    import jakarta.websocket.server.*;
                    @ServerEndpoint("/e")
                    public class E extends Parent<Point> {
                        @Override public void message(Point message) {}
                    }
                    """, List.of("OPEN open(SESSION Session) void", "CLOSE close() void")),
            new Valid("the public method of a superclass that is not public", """
                    package a;
                    import jakarta.websocket.*;
                    import jakarta.websocket.server.*;
                    @ServerEndpoint("/e")
                    public class E extends Closed {}
                    class Closed {
                        @OnOpen public void open() {}
                    }
                    """, List.of("OPEN open() void")),
            new Valid("methods the package sees, a static one, and one that throws", endpoint("/e", """
                    @OnOpen void open() throws Exception {}
                    @OnClose public static void close() throws Throwable {}
                    """), List.of("OPEN open() void", "CLOSE close() void")),
            new Valid("one method for two events", endpoint("/e", """
                    @OnOpen @OnClose public void both(Session s) {}
                    """), List.of("OPEN both(SESSION Session) void", "CLOSE both(SESSION Session) void")),
            new Valid("a generic message", endpoint("value = \"/e\", decoders = E.Names.class", """
                    public static class Names implements Decoder.Text<java.util.List<String>> {
                        public java.util.List<String> decode(String s) { return null; }
                        public boolean willDecode(String s) { return true; }
                    }
                    @OnMessage public void text(java.util.List<String> m) {}
                    """), List.of("MESSAGE text(MESSAGE List) void")),
            new Valid("a trailing slash", endpoint("/e/f/", ""), List.of()));

    static final List<Invalid> INVALID = List.of(
            new Invalid("an empty path", endpoint("", ""), "starts with '/'"),
            new Invalid("a relative path", endpoint("e", ""), "starts with '/'"),
            new Invalid("an empty segment", endpoint("/e//f", ""), "no empty segment"),
            new Invalid("a trailing slash after a variable", endpoint("/{e}/", ""), "no empty segment"),
            new Invalid("a dot segment", endpoint("/e/../f", ""), "no '.' or '..' segment"),
            new Invalid("a part of a segment as a variable", endpoint("/e{f}", ""), "a whole segment"),
            new Invalid("a variable without a name", endpoint("/{}", ""), "Invalid path variable '{}'"),
            new Invalid("a repeated variable", endpoint("/{e}/{e}", ""), "'e' is repeated"),
            new Invalid("two methods for the opening", endpoint("/e", """
                    @OnOpen public void one() {}
                    @OnOpen public void two() {}
                    """), "a.E.two: only one method is annotated with @OnOpen, and a.E.one is already"),
            new Invalid("two methods for the close", endpoint("/e", """
                    @OnClose public void one() {}
                    @OnClose public void two() {}
                    """), "@OnClose"),
            new Invalid("two methods for the errors", endpoint("/e", """
                    @OnError public void one(Throwable t) {}
                    @OnError public void two(Throwable t) {}
                    """), "@OnError"),
            new Invalid("two methods for the text messages", endpoint("/e", """
                    @OnMessage public void one(String m) {}
                    @OnMessage public void two(java.io.Reader m) {}
                    """), "a.E.two: a.E.one already takes the text messages"),
            new Invalid("two methods for the binary messages", endpoint("/e", """
                    @OnMessage public void one(byte[] m) {}
                    @OnMessage public void two(java.nio.ByteBuffer m) {}
                    """), "already takes the binary messages"),
            new Invalid("two methods for the pongs", endpoint("/e", """
                    @OnMessage public void one(PongMessage m) {}
                    @OnMessage public void two(PongMessage m) {}
                    """), "already takes the pong messages"),
            new Invalid("a decoder of what another method takes", endpoint("value = \"/e\", "
                    + "decoders = PointText.class", """
                    @OnMessage public void one(Point m) {}
                    @OnMessage public void two(String m) {}
                    """), "already takes the text messages"),
            new Invalid("an unknown parameter of the opening", endpoint("/e", """
                    @OnOpen public void open(String s) {}
                    """), "a.E.open: @OnOpen takes a Session, an EndpointConfig and @PathParam parameters, "
                    + "not java.lang.String"),
            new Invalid("a close reason at the opening", endpoint("/e", """
                    @OnOpen public void open(CloseReason r) {}
                    """), "not jakarta.websocket.CloseReason"),
            new Invalid("two sessions", endpoint("/e", """
                    @OnClose public void close(Session a, Session b) {}
                    """), "jakarta.websocket.Session twice"),
            new Invalid("an error method without the error", endpoint("/e", """
                    @OnError public void error(Session s) {}
                    """), "a.E.error: @OnError needs a Throwable parameter"),
            new Invalid("an error method of one exception", endpoint("/e", """
                    @OnError public void error(java.io.IOException e) {}
                    """), "not java.io.IOException"),
            new Invalid("a path parameter of another type", endpoint("/{d}", """
                    @OnOpen public void open(@PathParam("d") java.util.Date d) {}
                    """), "a.E.open: a @PathParam is a String, a primitive or a boxed primitive, not java.util.Date"),
            new Invalid("a primitive no variable gives", endpoint("/e", """
                    @OnOpen public void open(@PathParam("n") int n) {}
                    """), "the path has no variable 'n', and an int cannot be null"),
            new Invalid("no message", endpoint("/e", """
                    @OnMessage public void text(Session s) {}
                    """), "a.E.text: @OnMessage needs one message parameter"),
            new Invalid("two messages", endpoint("/e", """
                    @OnMessage public void text(String a, String b) {}
                    """), "one message parameter"),
            new Invalid("parts of a stream", endpoint("/e", """
                    @OnMessage public void text(java.io.Reader m, boolean last) {}
                    """), "one message parameter"),
            new Invalid("an object without a decoder", endpoint("/e", """
                    @OnMessage public void text(Point m) {}
                    """), "a.E.text: no decoder of the endpoint gives a a.Point"),
            new Invalid("the subclass of what a decoder gives", endpoint("value = \"/e\", "
                    + "decoders = PointText.class", """
                    @OnMessage public void text(Object m) {}
                    """), "no decoder of the endpoint gives a java.lang.Object"),
            new Invalid("an object without an encoder", endpoint("/e", """
                    @OnMessage public Point text(String m) { return null; }
                    """), "a.E.text: no encoder of the endpoint takes a a.Point"),
            new Invalid("a message too large", endpoint("/e", """
                    @OnMessage(maxMessageSize = 2147483648L) public void text(String m) {}
                    """), "a.E.text: maxMessageSize is at most 2147483647"),
            new Invalid("an encoder without a type", endpoint("value = \"/e\", encoders = RawText.class", ""),
                    "a.RawText gives jakarta.websocket.Encoder.Text no exact type argument"),
            new Invalid("a private method", endpoint("/e", """
                    @OnOpen private void open() {}
                    """), "a.E.open: the package of the endpoint cannot call it"),
            new Invalid("a private message", endpoint("value = \"/e\", encoders = PointText.class", """
                    private static class Secret extends Point3 {}
                    @OnMessage public void text(Secret m) {}
                    """), "a.E.text: the package of the endpoint cannot name a.E.Secret"),
            new Invalid("a protected method of another package", """
                    package a;
                    import jakarta.websocket.server.*;
                    @ServerEndpoint("/e")
                    public class E extends b.Hidden {}
                    """, "b.Hidden.open: the package of the endpoint cannot call it"));

    private EndpointCorpus() {
    }

    /** The source of {@code a.E}: {@code annotation} is a path, or the elements of the annotation. */
    private static String endpoint(String annotation, String members) {
        String elements = annotation.contains("=") ? annotation : "\"" + annotation + "\"";
        return """
                package a;
                import jakarta.websocket.*;
                import jakarta.websocket.server.*;
                @ServerEndpoint(%s)
                public class E {
                %s
                }
                """.formatted(elements, members.indent(4));
    }
}
