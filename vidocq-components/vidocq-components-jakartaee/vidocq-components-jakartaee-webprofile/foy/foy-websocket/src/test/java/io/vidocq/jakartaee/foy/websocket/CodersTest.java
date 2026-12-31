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

import io.vidocq.jakartaee.foy.websocket.TestSessions.Recorder;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The choice, the forms and the lifecycle of the encoders and the decoders (WEBSOCKET.md section 9.7). */
@Timeout(30)
class CodersTest {

    static final List<String> CALLS = new CopyOnWriteArrayList<>();

    @BeforeEach
    void reset() {
        CALLS.clear();
    }

    // ---------------------------------------------------------------- coders

    interface Shape {
        String name();
    }

    record Circle(String name) implements Shape {
    }

    record Square(String name) implements Shape {
    }

    static final class ShapeText implements Encoder.Text<Shape> {
        @Override
        public String encode(Shape shape) {
            return "shape " + shape.name();
        }
    }

    static final class CircleText implements Encoder.Text<Circle> {
        @Override
        public String encode(Circle circle) {
            return "circle " + circle.name();
        }
    }

    static final class CircleWriter implements Encoder.TextStream<Circle> {
        @Override
        public void encode(Circle circle, Writer writer) throws IOException {
            writer.write("written ");
            writer.write(circle.name());
        }
    }

    static final class CircleBytes implements Encoder.Binary<Circle> {
        @Override
        public ByteBuffer encode(Circle circle) {
            return ByteBuffer.wrap(circle.name().getBytes(StandardCharsets.UTF_8));
        }
    }

    static final class CircleStream implements Encoder.BinaryStream<Circle> {
        @Override
        public void encode(Circle circle, OutputStream out) throws IOException {
            out.write(circle.name().getBytes(StandardCharsets.UTF_8));
        }
    }

    static final class HexInteger implements Encoder.Text<Integer> {
        @Override
        public String encode(Integer number) {
            return Integer.toHexString(number);
        }
    }

    static final class FailingEncoder implements Encoder.Text<Circle> {
        @Override
        public String encode(Circle circle) {
            throw new IllegalStateException("broken");
        }
    }

    static final class NullEncoder implements Encoder.Text<Circle> {
        @Override
        public String encode(Circle circle) {
            return null;
        }
    }

    /** Decodes any message, from a stream. */
    static final class AnyCircle implements Decoder.TextStream<Circle>, Decoder.BinaryStream<Circle> {
        @Override
        public Circle decode(Reader reader) throws IOException {
            return new Circle("reader " + reader.readAllAsString());
        }

        @Override
        public Circle decode(InputStream in) throws IOException {
            return new Circle("stream " + new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    static final class ShortCircle implements Decoder.Text<Circle>, Decoder.Binary<Circle> {
        @Override
        public boolean willDecode(String text) {
            return text.length() < 3;
        }

        @Override
        public Circle decode(String text) {
            return new Circle("text " + text);
        }

        /** Moves the position of the buffer, which the next call must not see. */
        @Override
        public boolean willDecode(ByteBuffer bytes) {
            int length = bytes.remaining();
            bytes.position(bytes.limit());
            return length < 3;
        }

        @Override
        public Circle decode(ByteBuffer bytes) {
            return new Circle("binary " + StandardCharsets.UTF_8.decode(bytes));
        }
    }

    static final class First implements Encoder.Text<Circle> {
        @Override
        public void init(EndpointConfig config) {
            CALLS.add("init first");
        }

        @Override
        public String encode(Circle circle) {
            return circle.name();
        }

        @Override
        public void destroy() {
            CALLS.add("destroy first");
            throw new IllegalStateException("broken destroy");
        }
    }

    static final class Second implements Encoder.Text<Circle> {
        @Override
        public void init(EndpointConfig config) {
            CALLS.add("init second");
        }

        @Override
        public String encode(Circle circle) {
            return circle.name();
        }

        @Override
        public void destroy() {
            CALLS.add("destroy second");
        }
    }

    static final class FailingInit implements Decoder.Text<Circle> {
        @Override
        public void init(EndpointConfig config) {
            throw new IllegalStateException("broken init");
        }

        @Override
        public boolean willDecode(String text) {
            return true;
        }

        @Override
        public Circle decode(String text) {
            return new Circle(text);
        }

        @Override
        public void destroy() {
            CALLS.add("destroy failing");
        }
    }

    /** Counts the threads inside it. */
    static final class SlowEncoder implements Encoder.Text<Circle> {
        static final AtomicInteger INSIDE = new AtomicInteger();
        static final AtomicInteger MOST = new AtomicInteger();
        static volatile CountDownLatch entered = new CountDownLatch(1);
        static volatile CountDownLatch gate = new CountDownLatch(1);

        @Override
        public String encode(Circle circle) {
            MOST.accumulateAndGet(INSIDE.incrementAndGet(), Math::max);
            entered.countDown();
            try {
                assertTrue(gate.await(10, TimeUnit.SECONDS), "the gate never opened");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                INSIDE.decrementAndGet();
            }
            return circle.name();
        }
    }

    /** Implements the bare interface only. */
    static final class Formless implements Encoder {
    }

    // ---------------------------------------------------------------- encoding

    @Test
    void theFirstEncoderOfTheTypeOrOfASupertypeWins() throws Exception {
        var circle = new Circle("c");

        assertEquals("circle c", encoders(CircleText.class, ShapeText.class).encode(circle));
        assertEquals("shape c", encoders(ShapeText.class, CircleText.class).encode(circle));
        assertEquals("shape s", encoders(CircleText.class, ShapeText.class).encode(new Square("s")));
    }

    @Test
    void eachFormOfEncoderGivesItsMessage() throws Exception {
        var circle = new Circle("c");
        var bytes = ByteBuffer.wrap(new byte[] {'c'});

        assertEquals("written c", encoders(CircleWriter.class).encode(circle));
        assertEquals(bytes, encoders(CircleBytes.class).encode(circle));
        assertEquals(bytes, encoders(CircleStream.class).encode(circle));
    }

    @Test
    void anEncoderReplacesTheDefaultOfItsType() throws Exception {
        assertEquals("255", encoders().encode(255));
        assertEquals("ff", encoders(HexInteger.class).encode(255));
        assertEquals("255", encoders(HexInteger.class).encode(255L), "a Long is no Integer");
        assertEquals("text", encoders(HexInteger.class).encode("text"));
        assertEquals(ByteBuffer.wrap(new byte[] {1}), encoders().encode(new byte[] {1}));
    }

    @Test
    void aFailureToEncodeIsAnEncodeException() {
        var circle = new Circle("secret");
        for (Coders coders : List.of(encoders(FailingEncoder.class), encoders(NullEncoder.class),
                encoders(HexInteger.class))) {
            var thrown = assertThrows(EncodeException.class, () -> coders.encode(circle));
            assertSame(circle, thrown.getObject());
            assertFalse(thrown.getMessage().contains("secret"), thrown.getMessage());
        }
        Coders none = encoders();
        assertThrows(IllegalArgumentException.class, () -> none.encode(null));
    }

    @Test
    void theEncodersRunOneAtATime() throws Exception {
        SlowEncoder.entered = new CountDownLatch(1);
        SlowEncoder.gate = new CountDownLatch(1);
        SlowEncoder.MOST.set(0);
        Coders coders = encoders(SlowEncoder.class);
        var threads = new CopyOnWriteArrayList<Thread>();
        for (int i = 0; i < 2; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    coders.encode(new Circle("c"));
                } catch (EncodeException | IOException e) {
                    CALLS.add(e.toString());
                }
            }));
        }
        assertTrue(SlowEncoder.entered.await(10, TimeUnit.SECONDS));
        // One is inside, held by the gate: the other can only wait for the lock.
        while (threads.stream().anyMatch(t -> t.isAlive() && t.getState() != Thread.State.WAITING
                && t.getState() != Thread.State.TIMED_WAITING)) {
            Thread.onSpinWait();
        }
        SlowEncoder.gate.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        assertEquals(1, SlowEncoder.MOST.get());
        assertEquals(List.of(), List.copyOf(CALLS));
    }

    // ---------------------------------------------------------------- decoding

    @Test
    void theFirstDecoderThatAcceptsTheMessageWins() throws Exception {
        Coders coders = decoders(ShortCircle.class, AnyCircle.class);
        String type = Circle.class.descriptorString();

        assertEquals(new Circle("text ab"), coders.decodeText(type, "ab"));
        assertEquals(new Circle("reader abc"), coders.decodeText(type, "abc"));
        assertEquals(new Circle("binary ab"), coders.decodeBinary(type, "ab".getBytes(StandardCharsets.UTF_8)));
        assertEquals(new Circle("stream abc"), coders.decodeBinary(type, "abc".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aMessageNoDecoderAcceptsIsADecodeException() {
        Coders coders = decoders(ShortCircle.class);
        String type = Circle.class.descriptorString();
        byte[] data = "too long".getBytes(StandardCharsets.UTF_8);

        assertEquals("too long", assertThrows(DecodeException.class,
                () -> coders.decodeText(type, "too long")).getText());
        assertEquals(ByteBuffer.wrap(data), assertThrows(DecodeException.class,
                () -> coders.decodeBinary(type, data)).getBytes());
    }

    @Test
    void aDecoderServesItsExactType() {
        Coders coders = decoders(ShortCircle.class);

        assertTrue(coders.decodesText(Circle.class.descriptorString()));
        assertTrue(coders.decodesBinary(Circle.class.descriptorString()));
        assertFalse(coders.decodesText(Shape.class.descriptorString()));
        assertFalse(coders.decodesBinary(Shape.class.descriptorString()));
    }

    // ---------------------------------------------------------------- lifecycle

    @Test
    void aFailedInitDestroysOnlyWhatWasInitialized() {
        Coders coders = coders(List.of(First.class, Second.class), List.of(FailingInit.class));

        assertThrows(IllegalStateException.class, () -> coders.init(null));
        coders.destroy();
        coders.destroy();

        assertEquals(List.of("init first", "init second", "destroy first", "destroy second"), List.copyOf(CALLS),
                "each once, also after one that throws");
    }

    @Test
    void anEncoderDoesNotRunOnceDestroyed() {
        Coders coders = encoders(CircleText.class);
        coders.init(null);
        coders.destroy();
        var circle = new Circle("c");

        assertThrows(IOException.class, () -> coders.encode(circle));
    }

    @Test
    void aFailedInitClosesTheSessionAsAFailedOnOpen() {
        var opened = new AtomicInteger();
        var endpoint = new Recorder(_ -> opened.incrementAndGet());
        var peer = new FakePeer();

        FoySession session = TestSessions.session(endpoint, List.of(First.class), List.of(FailingInit.class));
        session.onOpen(peer);

        assertEquals(0, opened.get(), "onOpen never runs without its coders");
        assertEquals("broken init", endpoint.errors.getFirst().getMessage());
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");
        assertEquals(1, endpoint.closes.size());
        assertEquals(List.of("init first", "destroy first"), List.copyOf(CALLS));
    }

    @Test
    void aFailureToEncodeIsTheResultOfAnAsynchronousSend() {
        FoySession session = TestSessions.session(new Recorder(), List.of(FailingEncoder.class), List.of());
        session.onOpen(new FakePeer());
        var circle = new Circle("c");
        var results = new CopyOnWriteArrayList<Throwable>();

        session.getAsyncRemote().sendObject(circle, result -> results.add(result.getException()));
        var future = session.getAsyncRemote().sendObject(circle);

        assertInstanceOf(EncodeException.class, results.getFirst());
        assertInstanceOf(EncodeException.class, assertThrows(ExecutionException.class,
                future::get).getCause());
        assertThrows(EncodeException.class, () -> session.getBasicRemote().sendObject(circle));
    }

    // ---------------------------------------------------------------- checks

    @Test
    void aCoderOfNoFormIsRefused() {
        var config = config(List.of(Formless.class), List.of());

        var thrown = assertThrows(IllegalStateException.class, () -> Coders.check(config));

        assertTrue(thrown.getMessage().contains(Formless.class.getName()), thrown.getMessage());
    }

    private static Coders encoders(Class<?>... types) {
        return coders(List.of(types), List.of());
    }

    private static Coders decoders(Class<?>... types) {
        return coders(List.of(), List.of(types));
    }

    private static Coders coders(List<Class<?>> encoders, List<Class<?>> decoders) {
        return TestSessions.coders(config(encoders, decoders));
    }

    private static ServerEndpointConfig config(List<Class<?>> encoders, List<Class<?>> decoders) {
        return TestSessions.config(Endpoint.class, encoders, decoders);
    }
}
