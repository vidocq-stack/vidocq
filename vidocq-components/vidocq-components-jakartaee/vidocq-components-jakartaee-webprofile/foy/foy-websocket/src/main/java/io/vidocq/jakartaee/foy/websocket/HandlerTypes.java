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

import jakarta.websocket.MessageHandler;

import java.util.Map;
import java.util.Set;

/**
 * The message type of a handler given without its type, {@code Session.addMessageHandler(MessageHandler)}
 * (WEBSOCKET.md section 5.4): the type argument of {@code MessageHandler.Whole<T>} or
 * {@code MessageHandler.Partial<T>}, read from the class file of the handler ({@link TypeArguments}).
 */
final class HandlerTypes {

    /** Each handler class is read once; a class whose type cannot be resolved is read at each call. */
    private static final ClassValue<String> TYPES = new ClassValue<>() {
        @Override
        protected String computeValue(Class<?> type) {
            return resolve(type);
        }
    };

    private HandlerTypes() {
    }

    /**
     * The descriptor of the message type of {@code handlerClass}: {@code Ljava/lang/String;},
     * {@code Ljava/nio/ByteBuffer;}, {@code [B}, {@code Ljava/io/Reader;}, {@code Ljava/io/InputStream;},
     * {@code Ljakarta/websocket/PongMessage;}, or the erasure of another type.
     *
     * @throws IllegalStateException when the type is unknown: a lambda (a hidden class has no
     *                               class file), a class file out of reach, or a type variable no
     *                               subclass binds
     */
    static String messageType(Class<?> handlerClass) {
        return TYPES.get(handlerClass);
    }

    private static String resolve(Class<?> handlerClass) {
        if (handlerClass.isHidden()) {
            throw unknown(handlerClass, "a lambda or another hidden class keeps no type argument");
        }
        Map<Class<?>, String> types =
                TypeArguments.of(handlerClass, Set.of(MessageHandler.Whole.class, MessageHandler.Partial.class));
        // Partial first: a handler that is both is registered as a partial one.
        String type = types.getOrDefault(MessageHandler.Partial.class, types.get(MessageHandler.Whole.class));
        if (type == null) {
            throw unknown(handlerClass, "neither it nor a supertype gives MessageHandler.Whole or "
                    + "MessageHandler.Partial an exact type argument");
        }
        return type;
    }

    private static IllegalStateException unknown(Class<?> handlerClass, String why) {
        return new IllegalStateException("Cannot tell the message type of " + handlerClass.getName() + ": " + why
                + ". Register it with addMessageHandler(Class, handler)");
    }
}
