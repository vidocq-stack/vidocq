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

import io.vidocq.jakartaee.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor.Kind;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor.Method;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor.Parameter;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor.Role;
import io.vidocq.jakartaee.foy.spi.log.WarningLimiter;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DecodeException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;

import java.io.IOException;
import java.io.Reader;
import java.util.List;

/**
 * Turns the callbacks of one session into the calls of the annotated methods of its endpoint, through the companion
 * of the class (WEBSOCKET.md section 9.6).
 *
 * <p>What a method throws, and a path parameter, a message or a return value that does not convert, reach the
 * {@code @OnError} method as they are. Without one, or when it fails too, a WARNING names the endpoint, at most once a
 * minute, since a client can repeat the error at will; the others go to {@code DEBUG}.
 */
final class AnnotatedEndpointAdapter extends Endpoint {

    private static final System.Logger LOG = System.getLogger(AnnotatedEndpointAdapter.class.getName());

    /** Carries a checked exception through a callback of the API to {@link #onError}, which unwraps it. */
    private static final class CallFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CallFailure(Throwable cause) {
            super(cause);
        }
    }

    private final AnnotatedEndpoint companion;
    private final String name;
    private final List<Method> methods;
    private final Object target;
    private final Coders coders;
    private final WarningLimiter warnings;
    /** Set by {@link #onOpen}, before any other callback. */
    private EndpointConfig config;

    /**
     * @param companion calls the methods of the endpoint
     * @param name     the class of the endpoint, for the log
     * @param target   its instance for this connection
     * @param coders   the encoders and the decoders of this connection
     * @param warnings holds back the WARNING lines of the endpoints of the application
     */
    AnnotatedEndpointAdapter(AnnotatedEndpoint companion, String name, Object target, Coders coders,
                             WarningLimiter warnings) {
        this.companion = companion;
        this.name = name;
        this.methods = companion.endpoint().methods();
        this.target = target;
        this.coders = coders;
        this.warnings = warnings;
    }

    // ---------------------------------------------------------------- callbacks

    /** Registers the message methods, then calls {@code @OnOpen}, which may register none of the same native type. */
    @Override
    public void onOpen(Session session, EndpointConfig endpointConfig) {
        config = endpointConfig;
        for (int i = 0; i < methods.size(); i++) {
            if (methods.get(i).kind() == Kind.MESSAGE) {
                register(session, i);
            }
        }
        int open = indexOf(Kind.OPEN);
        if (open >= 0) {
            call(open, session, null);
        }
    }

    @Override
    public void onClose(Session session, CloseReason closeReason) {
        int close = indexOf(Kind.CLOSE);
        if (close >= 0) {
            call(close, session, closeReason);
        }
    }

    @Override
    public void onError(Session session, Throwable thrown) {
        Throwable error = unwrapped(thrown);
        int method = indexOf(Kind.ERROR);
        if (method < 0) {
            warn("The WebSocket endpoint " + name + " has no @OnError method for this error", error);
            return;
        }
        try {
            call(method, session, error);
        } catch (RuntimeException e) {
            Throwable failure = unwrapped(e);
            if (!failure.equals(error)) {
                failure.addSuppressed(error);
            }
            warn("The @OnError method " + name + "." + methods.get(method).name() + " failed", failure);
        }
    }

    private static Throwable unwrapped(Throwable thrown) {
        return thrown instanceof CallFailure failure ? failure.getCause() : thrown;
    }

    private void warn(String message, Throwable error) {
        long heldBack = warnings.admit(name);
        if (heldBack < 0) {
            LOG.log(System.Logger.Level.DEBUG, message, error);
        } else {
            LOG.log(System.Logger.Level.WARNING, heldBack == 0 ? message
                    : message + " (" + heldBack + " more since the previous warning, logged at DEBUG)", error);
        }
    }

    // ---------------------------------------------------------------- messages

    /** Registers the message method {@code index}, with its limit on the size of its native type. */
    private void register(Session session, int index) {
        Method method = methods.get(index);
        Class<?> declared = method.parameters().stream().filter(p -> p.role() == Role.MESSAGE).findFirst()
                .orElseThrow().type();
        Class<?> type = TextValues.boxed(declared);
        boolean partial = method.parameters().stream().anyMatch(p -> p.role() == Role.LAST);
        boolean text = !partial && coders.decodesText(type.descriptorString());
        boolean binary = !partial && coders.decodesBinary(type.descriptorString());
        boolean decoded = text || binary;
        boolean built = !decoded && TextValues.isBuiltFromText(type);
        if (!decoded && type != PongMessage.class) {
            text = built || type == String.class || type == Reader.class;
            binary = !text;
        }
        limit(session, method.maxMessageSize(), text, binary, partial);
        if (built) {
            session.addMessageHandler(String.class, message -> receive(index, session,
                    build(declared, message, "the message")));
        } else if (partial) {
            addPartial(session, type, index);
        } else {
            addWhole(session, type, index);
        }
    }

    /**
     * Gives the session the limit of a method. The Javadoc of {@code maxMessageSize} leaves the methods that take parts
     * out: theirs never lowers what a part may hold, but a larger one lets larger parts in.
     */
    private static void limit(Session session, long maxMessageSize, boolean text, boolean binary, boolean partial) {
        if (maxMessageSize < 0) {
            return;
        }
        int size = Math.toIntExact(maxMessageSize);
        if (text) {
            session.setMaxTextMessageBufferSize(
                    partial ? Math.max(size, session.getMaxTextMessageBufferSize()) : size);
        }
        if (binary) {
            session.setMaxBinaryMessageBufferSize(
                    partial ? Math.max(size, session.getMaxBinaryMessageBufferSize()) : size);
        }
    }

    private <T> void addWhole(Session session, Class<T> type, int index) {
        MessageHandler.Whole<T> handler = message -> receive(index, session, message);
        session.addMessageHandler(type, handler);
    }

    private <T> void addPartial(Session session, Class<T> type, int index) {
        MessageHandler.Partial<T> handler = (message, last) -> receive(index, session, new Part(message, last));
        session.addMessageHandler(type, handler);
    }

    /** What a method that takes parts is called with. */
    private record Part(Object message, boolean last) {
    }

    /** Calls the message method {@code index}, then sends what it returned, if the session still takes messages. */
    private void receive(int index, Session session, Object message) {
        Object answer = call(index, session, message);
        if (answer == null || (session instanceof FoySession foy && !foy.takesMessages())) {
            return;
        }
        try {
            session.getBasicRemote().sendObject(answer);
        } catch (IOException | EncodeException e) {
            throw new CallFailure(e);
        }
    }

    // ---------------------------------------------------------------- calls

    /** The index of the only method of {@code kind}, {@code -1} without one. */
    private int indexOf(Kind kind) {
        for (int i = 0; i < methods.size(); i++) {
            if (methods.get(i).kind() == kind) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Calls the method {@code index}.
     *
     * @param event what the callback is about: the close reason, the error or the message, {@code null} for an opening
     * @throws CallFailure when the method throws a checked exception, or a path parameter does not convert
     */
    private Object call(int index, Session session, Object event) {
        Object[] arguments = methods.get(index).parameters().stream()
                .map(parameter -> argument(parameter, session, event)).toArray();
        try {
            return companion.call(index, target, arguments);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) { // NOSONAR java:S1181 - an Error went through; the method may declare any Throwable
            throw new CallFailure(e);
        }
    }

    private Object argument(Parameter parameter, Session session, Object event) {
        return switch (parameter.role()) {
            case SESSION -> session;
            case CONFIG -> config;
            case CLOSE_REASON, THROWABLE -> event;
            case MESSAGE -> event instanceof Part part ? part.message() : event;
            case LAST -> ((Part) event).last();
            case PATH_PARAMETER -> {
                String value = session.getPathParameters().get(parameter.name());
                if (value == null) {
                    yield unknownPathParameter(parameter.type());
                }
                yield parameter.type() == String.class ? value
                        : build(parameter.type(), value, "the path parameter '" + parameter.name() + "'");
            }
        };
    }

    /**
     * What a parameter gets for a name the path does not have: {@code null}, as the Javadoc of {@code PathParam} says,
     * but {@code false} for a {@code Boolean}. Section 4.3 builds a boxed value as its constructor of a {@code String}
     * does, which gives {@code false} for {@code null}; Tyrus and Tomcat do too, and the TCK counts on it
     * (BUG-20261229-62).
     */
    private static Object unknownPathParameter(Class<?> type) {
        return type == Boolean.class ? Boolean.FALSE : null;
    }

    private static Object build(Class<?> type, String text, String what) {
        try {
            return TextValues.of(type, text, what);
        } catch (DecodeException e) {
            throw new CallFailure(e);
        }
    }
}
