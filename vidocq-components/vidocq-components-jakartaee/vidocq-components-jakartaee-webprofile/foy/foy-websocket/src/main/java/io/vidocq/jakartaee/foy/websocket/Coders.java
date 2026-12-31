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

import jakarta.websocket.DecodeException;
import jakarta.websocket.Decoder;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.EndpointConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * The encoders and the decoders of one connection (WEBSOCKET.md section 9.7): an instance of each class its
 * endpoint config names, created by the handshake, initialized before {@code Endpoint.onOpen} and destroyed after
 * {@code Endpoint.onClose}.
 *
 * <p>An encoder serves the type it declares and its subtypes, a decoder the type it declares, and the first of the
 * list wins. Both come before what the container does by itself. The encoders run one at a time: the blocking and
 * the asynchronous remote may send on two threads. The lock is held while an object is encoded, never while the
 * message is written. The decoders run on the thread of the transport, one message at a time.
 */
final class Coders {

    private static final System.Logger LOG = System.getLogger(Coders.class.getName());

    /** The forms of an encoder, and of a decoder, in the order they are tried within a class. */
    private static final List<Class<?>> ENCODER_FORMS = List.of(Encoder.Text.class, Encoder.TextStream.class,
            Encoder.Binary.class, Encoder.BinaryStream.class);
    private static final List<Class<?>> DECODER_FORMS = List.of(Decoder.Text.class, Decoder.TextStream.class,
            Decoder.Binary.class, Decoder.BinaryStream.class);

    /** The type each form of a coder class declares; each class is read once. */
    private static final ClassValue<Map<Class<?>, String>> TYPES = new ClassValue<>() {
        @Override
        protected Map<Class<?>, String> computeValue(Class<?> coder) {
            var forms = new HashSet<>(ENCODER_FORMS);
            forms.addAll(DECODER_FORMS);
            return TypeArguments.of(coder, forms);
        }
    };

    /** The descriptors of a class and of all its supertypes. */
    private static final ClassValue<Set<String>> SUPERTYPES = new ClassValue<>() {
        @Override
        protected Set<String> computeValue(Class<?> type) {
            var descriptors = new HashSet<String>();
            addSupertypes(type, descriptors);
            return Set.copyOf(descriptors);
        }
    };

    /** Creates the coders: the component factory of the web application, during a handshake. */
    @FunctionalInterface
    interface Factory {
        <T> T newInstance(Class<T> type) throws InstantiationException;
    }

    /** Turns an object into a {@code String} or a {@code ByteBuffer}. */
    @FunctionalInterface
    private interface Encoding {
        Object encode(Object object) throws EncodeException, IOException;
    }

    /** Turns a message, a {@code String} or a {@code byte[]}, into an object. */
    @FunctionalInterface
    private interface Decoding<M> {
        Object decode(M message) throws DecodeException, IOException;
    }

    private record Encodes(String type, Encoder by, Encoding encoding) {
    }

    private record Decodes<M>(String type, Predicate<M> accepts, Decoding<M> decoding) {
    }

    private final List<Encoder> encoders = new ArrayList<>();
    private final List<Decoder> decoders = new ArrayList<>();
    private final List<Encodes> encodings = new ArrayList<>();
    private final List<Decodes<String>> textDecodings = new ArrayList<>();
    private final List<Decodes<byte[]>> binaryDecodings = new ArrayList<>();
    /** Held while an encoder runs, and while the coders are initialized and destroyed. */
    private final ReentrantLock lock = new ReentrantLock();
    /** What {@link #destroy()} has to destroy: the coders initialized so far, in order. Under {@link #lock}. */
    private final List<Runnable> destructions = new ArrayList<>();
    /** Under {@link #lock}. */
    private boolean destroyed;

    private Coders() {
    }

    /**
     * New instances of the coders {@code config} names.
     *
     * @throws InstantiationException when {@code factory} cannot create one
     */
    static Coders of(EndpointConfig config, Factory factory) throws InstantiationException {
        var coders = new Coders();
        for (Class<? extends Encoder> type : config.getEncoders()) {
            coders.add(factory.newInstance(type));
        }
        for (Class<? extends Decoder> type : config.getDecoders()) {
            coders.add(factory.newInstance(type));
        }
        return coders;
    }

    /**
     * Checks that the class file of each coder of {@code config} tells its type.
     *
     * @throws IllegalStateException when one does not, with a message that names it
     */
    static void check(EndpointConfig config) {
        config.getEncoders().forEach(type -> check(type, ENCODER_FORMS));
        config.getDecoders().forEach(type -> check(type, DECODER_FORMS));
    }

    private static void check(Class<?> coder, List<Class<?>> forms) {
        List<Class<?>> implemented = forms.stream().filter(form -> form.isAssignableFrom(coder)).toList();
        if (implemented.isEmpty()) {
            throw new IllegalStateException(coder.getName() + " implements none of "
                    + String.join(", ", forms.stream().map(Class::getCanonicalName).toList()));
        }
        Map<Class<?>, String> types = TYPES.get(coder);
        for (Class<?> form : implemented) {
            if (!types.containsKey(form)) {
                throw new IllegalStateException(coder.getName() + " gives " + form.getCanonicalName()
                        + " no exact type argument: Foy cannot tell which type it is for");
            }
        }
    }

    /**
     * The descriptors of the types an encoder class takes.
     *
     * @throws IllegalStateException as {@link #check(EndpointConfig)}
     */
    static List<String> encodedTypes(Class<?> encoder) {
        check(encoder, ENCODER_FORMS);
        return types(encoder, ENCODER_FORMS);
    }

    /**
     * The descriptors of the types a decoder class gives from a text.
     *
     * @throws IllegalStateException as {@link #check(EndpointConfig)}
     */
    static List<String> decodedFromText(Class<?> decoder) {
        check(decoder, DECODER_FORMS);
        return types(decoder, DECODER_FORMS.subList(0, 2));
    }

    /**
     * The descriptors of the types a decoder class gives from a binary message.
     *
     * @throws IllegalStateException as {@link #check(EndpointConfig)}
     */
    static List<String> decodedFromBinary(Class<?> decoder) {
        check(decoder, DECODER_FORMS);
        return types(decoder, DECODER_FORMS.subList(2, 4));
    }

    private static List<String> types(Class<?> coder, List<Class<?>> forms) {
        Map<Class<?>, String> types = TYPES.get(coder);
        return forms.stream().filter(types::containsKey).map(types::get).toList();
    }

    // ---------------------------------------------------------------- lifecycle

    /**
     * Initializes the encoders, then the decoders, in the order of the config. One that throws ends the
     * initialization; {@link #destroy()} then destroys those initialized before it.
     */
    void init(EndpointConfig config) {
        lock.lock();
        try {
            for (Encoder encoder : encoders) {
                encoder.init(config);
                destructions.add(encoder::destroy);
            }
            for (Decoder decoder : decoders) {
                decoder.init(config);
                destructions.add(decoder::destroy);
            }
        } finally {
            lock.unlock();
        }
    }

    /** Destroys the initialized coders, once an encoder in progress returned; one that throws is logged. */
    void destroy() {
        lock.lock();
        try {
            destroyed = true;
            for (Runnable destruction : destructions) {
                try {
                    destruction.run();
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "A WebSocket encoder or decoder failed in destroy()", e);
                }
            }
            destructions.clear();
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- encoding

    /**
     * The message of {@code object}: what the first encoder of its type gives, else a {@code String} or a boxed
     * primitive as text, a {@code ByteBuffer} or a {@code byte[]} as binary.
     *
     * @return a {@code String} or a {@code ByteBuffer}
     * @throws EncodeException when no encoder takes the type, or the encoder fails
     * @throws IOException     when the encoder throws one, or the session is closed
     */
    Object encode(Object object) throws EncodeException, IOException {
        Set<String> types = SUPERTYPES.get(FoySession.required(object, "object").getClass());
        for (Encodes encodes : encodings) {
            if (types.contains(encodes.type())) {
                return encode(object, encodes);
            }
        }
        return switch (object) {
            case String text -> text;
            case ByteBuffer buffer -> buffer;
            case byte[] bytes -> ByteBuffer.wrap(bytes);
            case Boolean _, Character _, Byte _, Short _, Integer _, Long _, Float _, Double _ ->
                    String.valueOf(object);
            default -> throw new EncodeException(object, "No encoder of the endpoint takes a "
                    + object.getClass().getName());
        };
    }

    private Object encode(Object object, Encodes encodes) throws EncodeException, IOException {
        String name = encodes.by().getClass().getName();
        Object message;
        lock.lock();
        try {
            if (destroyed) {
                throw new IOException("The WebSocket session is closed: its encoders are destroyed");
            }
            message = encodes.encoding().encode(object);
        } catch (RuntimeException e) {
            throw new EncodeException(object, "The encoder " + name + " failed", e);
        } finally {
            lock.unlock();
        }
        if (message == null) {
            throw new EncodeException(object, "The encoder " + name + " returned null");
        }
        return message;
    }

    // ---------------------------------------------------------------- decoding

    /** Whether a decoder makes objects of {@code type}, a descriptor, from text messages. */
    boolean decodesText(String type) {
        return textDecodings.stream().anyMatch(decodes -> decodes.type().equals(type));
    }

    /** Whether a decoder makes objects of {@code type}, a descriptor, from binary messages. */
    boolean decodesBinary(String type) {
        return binaryDecodings.stream().anyMatch(decodes -> decodes.type().equals(type));
    }

    /**
     * The object of {@code type} the first decoder that accepts {@code text} makes of it.
     *
     * @throws DecodeException when none accepts it, or the decoder refuses it
     * @throws IOException     when the decoder throws one
     */
    Object decodeText(String type, String text) throws DecodeException, IOException {
        for (Decodes<String> decodes : textDecodings) {
            if (decodes.type().equals(type) && decodes.accepts().test(text)) {
                return decodes.decoding().decode(text);
            }
        }
        throw new DecodeException(text, noDecoder("text", type));
    }

    /**
     * The object of {@code type} the first decoder that accepts {@code data} makes of it.
     *
     * @throws DecodeException when none accepts it, or the decoder refuses it
     * @throws IOException     when the decoder throws one
     */
    Object decodeBinary(String type, byte[] data) throws DecodeException, IOException {
        for (Decodes<byte[]> decodes : binaryDecodings) {
            if (decodes.type().equals(type) && decodes.accepts().test(data)) {
                return decodes.decoding().decode(data);
            }
        }
        throw new DecodeException(ByteBuffer.wrap(data), noDecoder("binary", type));
    }

    /** Never quotes the message: the application may log it. */
    private static String noDecoder(String kind, String type) {
        return "No decoder of the endpoint accepts this " + kind + " message as a " + type;
    }

    // ---------------------------------------------------------------- registration

    /** The types were read from the class file of the encoder: it takes what is given to it. */
    @SuppressWarnings("unchecked")
    private void add(Encoder encoder) {
        encoders.add(encoder);
        Map<Class<?>, String> types = TYPES.get(encoder.getClass());
        if (encoder instanceof Encoder.Text<?> text) {
            encodings.add(new Encodes(types.get(Encoder.Text.class), encoder, ((Encoder.Text<Object>) text)::encode));
        }
        if (encoder instanceof Encoder.TextStream<?> stream) {
            encodings.add(new Encodes(types.get(Encoder.TextStream.class), encoder, object -> {
                var writer = new StringWriter();
                ((Encoder.TextStream<Object>) stream).encode(object, writer);
                return writer.toString();
            }));
        }
        if (encoder instanceof Encoder.Binary<?> binary) {
            encodings.add(new Encodes(types.get(Encoder.Binary.class), encoder,
                    ((Encoder.Binary<Object>) binary)::encode));
        }
        if (encoder instanceof Encoder.BinaryStream<?> stream) {
            encodings.add(new Encodes(types.get(Encoder.BinaryStream.class), encoder, object -> {
                var out = new ByteArrayOutputStream();
                ((Encoder.BinaryStream<Object>) stream).encode(object, out);
                return ByteBuffer.wrap(out.toByteArray());
            }));
        }
    }

    private void add(Decoder decoder) {
        decoders.add(decoder);
        Map<Class<?>, String> types = TYPES.get(decoder.getClass());
        if (decoder instanceof Decoder.Text<?> text) {
            textDecodings.add(new Decodes<>(types.get(Decoder.Text.class), text::willDecode, text::decode));
        }
        if (decoder instanceof Decoder.TextStream<?> stream) {
            textDecodings.add(new Decodes<>(types.get(Decoder.TextStream.class), _ -> true,
                    message -> stream.decode(new StringReader(message))));
        }
        if (decoder instanceof Decoder.Binary<?> binary) {
            binaryDecodings.add(new Decodes<>(types.get(Decoder.Binary.class),
                    data -> binary.willDecode(ByteBuffer.wrap(data)), data -> binary.decode(ByteBuffer.wrap(data))));
        }
        if (decoder instanceof Decoder.BinaryStream<?> stream) {
            binaryDecodings.add(new Decodes<>(types.get(Decoder.BinaryStream.class), _ -> true,
                    data -> stream.decode(new ByteArrayInputStream(data))));
        }
    }

    private static void addSupertypes(Class<?> type, Set<String> descriptors) {
        if (type == null || !descriptors.add(type.descriptorString())) {
            return;
        }
        addSupertypes(type.getSuperclass(), descriptors);
        for (Class<?> each : type.getInterfaces()) {
            addSupertypes(each, descriptors);
        }
    }
}
