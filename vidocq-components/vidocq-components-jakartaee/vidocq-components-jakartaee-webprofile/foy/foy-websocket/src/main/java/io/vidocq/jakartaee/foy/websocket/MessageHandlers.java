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
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The message handlers of one session: at most one per native message type, text, binary and pong
 * (WEBSOCKET.md section 5.4). A handler receives the message in the form its type asks for; a
 * partial handler receives a fragmented message part by part, and one of a single frame as its last part. A binary
 * message is copied before it reaches a handler, since the transport's buffer is only valid for its
 * callback.
 *
 * <p>A whole-message handler of a type the endpoint has a decoder for receives what the decoder makes, a
 * {@code String} or a {@code ByteBuffer} included; with decoders of both native types, it takes the text and the
 * binary messages (WEBSOCKET.md section 9.7).
 */
final class MessageHandlers {

    private static final String STRING = "Ljava/lang/String;";
    private static final String READER = "Ljava/io/Reader;";
    private static final String BYTE_BUFFER = "Ljava/nio/ByteBuffer;";
    private static final String BYTES = "[B";
    private static final String INPUT_STREAM = "Ljava/io/InputStream;";
    private static final String PONG_MESSAGE = "Ljakarta/websocket/PongMessage;";

    /** The native message types, as the refusal of a second handler names them. */
    private static final String TEXT_KIND = "text";
    private static final String BINARY_KIND = "binary";

    /** A registered handler, whether it takes a message in parts, and how a message, or a part, reaches it. */
    private record Slot<M>(MessageHandler handler, boolean partial, Delivery<M> delivery) {
    }

    /** How a message reaches a handler: an exception of a decoder, or of the handler, reaches the caller. */
    @FunctionalInterface
    private interface Delivery<M> {
        void accept(M message, boolean last) throws DecodeException, IOException;
    }

    /** The form a handler receives a message in. */
    @FunctionalInterface
    private interface Form<M> {
        Object of(M message) throws DecodeException, IOException;
    }

    private final Coders coders;

    private final AtomicReference<Slot<String>> textSlot = new AtomicReference<>();
    private final AtomicReference<Slot<ByteBuffer>> binarySlot = new AtomicReference<>();
    private final AtomicReference<Slot<ByteBuffer>> pongSlot = new AtomicReference<>();

    /** @param coders the decoders of the connection */
    MessageHandlers(Coders coders) {
        this.coders = coders;
    }

    /**
     * Registers a whole-message handler of {@code type}.
     *
     * @throws IllegalStateException when a handler of the same native type is registered, or the
     *                               type needs a decoder the endpoint does not have
     */
    <T> void add(Class<T> type, MessageHandler.Whole<T> handler) {
        register(type.descriptorString(), handler, false);
    }

    /**
     * Registers a partial-message handler of {@code type}: {@code String}, {@code ByteBuffer} or {@code byte[]}.
     *
     * @throws IllegalStateException when a handler of the same native type is registered, or the
     *                               type is another one
     */
    <T> void add(Class<T> type, MessageHandler.Partial<T> handler) {
        register(type.descriptorString(), handler, true);
    }

    /**
     * Registers a handler whose type its class file tells ({@link HandlerTypes}).
     *
     * @throws IllegalStateException when the type cannot be told (a lambda), a handler of the same
     *                               native type is registered, or the type needs a decoder the endpoint does not have
     */
    void add(MessageHandler handler) {
        register(HandlerTypes.messageType(handler.getClass()), handler, handler instanceof MessageHandler.Partial<?>);
    }

    /** Unregisters {@code handler}; no effect when it is not registered. */
    void remove(MessageHandler handler) {
        textSlot.getAndUpdate(slot -> holds(slot, handler) ? null : slot);
        binarySlot.getAndUpdate(slot -> holds(slot, handler) ? null : slot);
        pongSlot.getAndUpdate(slot -> holds(slot, handler) ? null : slot);
    }

    /** The registered handlers. */
    Set<MessageHandler> all() {
        return Stream.of(textSlot.get(), binarySlot.get(), pongSlot.get())
                .filter(Objects::nonNull)
                .map(Slot::handler)
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Delivers a text message to the text handler, if any. */
    void text(String message) throws DecodeException, IOException {
        deliver(textSlot, message);
    }

    /** Whether the handler of the text messages, or of the binary ones, takes them in parts. */
    boolean takesParts(boolean text) {
        Slot<?> slot = text ? textSlot.get() : binarySlot.get();
        return slot != null && slot.partial();
    }

    /** Delivers a part of a text message to the partial text handler, if any. */
    void textPart(String part, boolean last) throws DecodeException, IOException {
        deliverPart(textSlot, part, last);
    }

    /** Delivers a part of a binary message to the partial binary handler, if any; {@code part} is valid for this call. */
    void binaryPart(ByteBuffer part, boolean last) throws DecodeException, IOException {
        deliverPart(binarySlot, part, last);
    }

    /** Delivers a binary message to the binary handler, if any; {@code data} is valid for this call only. */
    void binary(ByteBuffer data) throws DecodeException, IOException {
        deliver(binarySlot, data);
    }

    /** Delivers a pong to the pong handler, if any; {@code data} is valid for this call only. */
    void pong(ByteBuffer data) throws DecodeException, IOException {
        deliver(pongSlot, data);
    }

    private static <M> void deliver(AtomicReference<Slot<M>> slot, M message)
            throws DecodeException, IOException {
        Slot<M> registered = slot.get();
        if (registered != null) {
            registered.delivery().accept(message, true);
        }
    }

    /** A handler of whole messages that replaced a partial one inside a message hears nothing of the rest of it. */
    private static <M> void deliverPart(AtomicReference<Slot<M>> slot, M part, boolean last)
            throws DecodeException, IOException {
        Slot<M> registered = slot.get();
        if (registered != null && registered.partial()) {
            registered.delivery().accept(part, last);
        }
    }

    private void register(String type, MessageHandler handler, boolean partial) {
        boolean text = !partial && coders.decodesText(type);
        boolean binary = !partial && coders.decodesBinary(type);
        if (text || binary) {
            registerDecoded(type, handler, text, binary);
            return;
        }
        switch (type) {
            case STRING -> claim(textSlot, TEXT_KIND, slot(handler, partial, (String message) -> message));
            case BYTE_BUFFER -> claim(binarySlot, BINARY_KIND, slot(handler, partial,
                    (ByteBuffer data) -> ByteBuffer.wrap(FoySession.bytesOf(data))));
            case BYTES -> claim(binarySlot, BINARY_KIND, slot(handler, partial, FoySession::bytesOf));
            case READER -> {
                requireWhole(partial, type);
                claim(textSlot, TEXT_KIND, slot(handler, false, StringReader::new));
            }
            case INPUT_STREAM -> {
                requireWhole(partial, type);
                claim(binarySlot, BINARY_KIND, slot(handler, false,
                        (ByteBuffer data) -> new ByteArrayInputStream(FoySession.bytesOf(data))));
            }
            case PONG_MESSAGE -> {
                requireWhole(partial, type);
                claim(pongSlot, "pong", slot(handler, false, MessageHandlers::pongOf));
            }
            default -> {
                requireWhole(partial, type);
                throw new IllegalStateException("A message handler of " + type
                        + " needs a decoder of that type, and the endpoint has none");
            }
        }
    }

    /** Registers a handler of what the decoders make, for the text messages, the binary ones, or both. */
    private void registerDecoded(String type, MessageHandler handler, boolean text, boolean binary) {
        if (text) {
            claim(textSlot, TEXT_KIND, slot(handler, false,
                    (String message) -> coders.decodeText(type, message)));
        }
        if (binary) {
            try {
                claim(binarySlot, BINARY_KIND, slot(handler, false,
                        (ByteBuffer data) -> coders.decodeBinary(type, FoySession.bytesOf(data))));
            } catch (IllegalStateException e) {
                if (text) {
                    textSlot.getAndUpdate(slot -> holds(slot, handler) ? null : slot);
                }
                throw e;
            }
        }
    }

    /**
     * The slot of {@code handler}, which a message reaches in the form {@code form} gives it. The descriptor of
     * the handler's type chose {@code form}, so the handler accepts what it returns.
     */
    @SuppressWarnings("unchecked")
    private static <M> Slot<M> slot(MessageHandler handler, boolean partial, Form<M> form) {
        if (partial) {
            var target = (MessageHandler.Partial<Object>) handler;
            return new Slot<>(handler, true, (message, last) -> target.onMessage(form.of(message), last));
        }
        if (!(handler instanceof MessageHandler.Whole<?>)) {
            throw new IllegalStateException(handler.getClass().getName()
                    + " is neither a MessageHandler.Whole nor a MessageHandler.Partial");
        }
        var target = (MessageHandler.Whole<Object>) handler;
        return new Slot<>(handler, false, (message, _) -> target.onMessage(form.of(message)));
    }

    private static void requireWhole(boolean partial, String type) {
        if (partial) {
            throw new IllegalStateException("A partial message handler takes String, ByteBuffer or byte[], not "
                    + type);
        }
    }

    private static PongMessage pongOf(ByteBuffer data) {
        ByteBuffer copy = ByteBuffer.wrap(FoySession.bytesOf(data));
        return () -> copy;
    }

    private static <M> void claim(AtomicReference<Slot<M>> slot, String kind, Slot<M> claimed) {
        if (!slot.compareAndSet(null, claimed)) {
            throw new IllegalStateException("A " + kind + " message handler is already registered");
        }
    }

    private static boolean holds(Slot<?> slot, MessageHandler handler) {
        return slot != null && handler.equals(slot.handler());
    }
}
