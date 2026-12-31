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

import java.util.Map;
import java.util.function.Function;

/**
 * Builds a primitive, or its boxed class, from a text: a message or a path parameter (Jakarta WebSocket 2.2 sections
 * 4.3 and 4.7).
 */
final class TextValues {

    private static final Map<Class<?>, Class<?>> BOXES = Map.of(boolean.class, Boolean.class,
            char.class, Character.class, byte.class, Byte.class, short.class, Short.class, int.class, Integer.class,
            long.class, Long.class, float.class, Float.class, double.class, Double.class);

    private static final Map<Class<?>, Function<String, Object>> CONVERSIONS = Map.of(Boolean.class, Boolean::valueOf,
            Character.class, TextValues::character, Byte.class, Byte::valueOf, Short.class, Short::valueOf,
            Integer.class, Integer::valueOf, Long.class, Long::valueOf, Float.class, Float::valueOf,
            Double.class, Double::valueOf);

    private TextValues() {
    }

    /** The boxed class of a primitive, any other type itself. */
    static Class<?> boxed(Class<?> type) {
        return BOXES.getOrDefault(type, type);
    }

    /** Whether {@code type} is a primitive or a boxed one. */
    static boolean isBuiltFromText(Class<?> type) {
        return CONVERSIONS.containsKey(boxed(type));
    }

    /**
     * The value {@code text} gives a {@code type} that {@link #isBuiltFromText}.
     *
     * @param what what {@code text} is, for the message of the exception, which never quotes {@code text}: the
     *             application may log it
     * @throws DecodeException when {@code text} is no such value; its cause, which quotes the text, is left out
     */
    static Object of(Class<?> type, String text, String what) throws DecodeException {
        try {
            return CONVERSIONS.get(boxed(type)).apply(text);
        } catch (IllegalArgumentException _) {
            throw new DecodeException(text, what + " is not a value of the type " + type.getName());
        }
    }

    /** The first character: the TCK sends "Echar" to a method that takes a {@code char}. */
    private static Character character(String text) {
        if (text.isEmpty()) {
            throw new IllegalArgumentException("no character");
        }
        return text.charAt(0);
    }
}
