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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.data.dev;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * The parameter types of spec §4 that are no entity: their JSON Schema, their conversion from the JSON the page
 * sends, and the JSON of a value a method returns (spec §6). A value never converts approximately: a fraction for an
 * integer, a number out of range, an unknown constant, a malformed date are refused with why.
 */
final class Scalars {

    private static final Set<Class<?>> INTEGERS = Set.of(int.class, Integer.class, long.class, Long.class,
            short.class, Short.class, byte.class, Byte.class, BigInteger.class);
    private static final Set<Class<?>> NUMBERS =
            Set.of(double.class, Double.class, float.class, Float.class, BigDecimal.class);
    private static final Set<Class<?>> DATE_TIMES =
            Set.of(LocalDateTime.class, Instant.class, OffsetDateTime.class, ZonedDateTime.class);
    private static final Map<Class<?>, String> PRIMITIVES = Map.of(Integer.class, "int", Long.class, "long",
            Short.class, "short", Byte.class, "byte", Double.class, "double", Float.class, "float");
    /** The most integer digits read: past it a value is out of the range of every type, BigInteger included. */
    private static final int MAX_DIGITS = 1000;
    private static final String STRING = "string";
    private static final String FORMAT = "format";
    private static final String DATE_TIME = "date-time";
    private static final String NOT_A_NUMBER = "not a number";

    private Scalars() {}

    /** A JSON object of these names and values, in this order: {@code object("type", "string")}. */
    static Map<String, Object> object(Object... namesAndValues) {
        Map<String, Object> object = new LinkedHashMap<>();
        for (int i = 0; i + 1 < namesAndValues.length; i += 2) {
            object.put((String) namesAndValues[i], namesAndValues[i + 1]);
        }
        return object;
    }

    /** The JSON Schema of {@code type}, or {@code null} when §4 does not support it. */
    static Map<String, Object> schema(Class<?> type) {
        if (type == String.class) {
            return object("type", STRING);
        }
        if (type == char.class || type == Character.class) {
            return object("type", STRING, "maxLength", 1);
        }
        if (INTEGERS.contains(type)) {
            return object("type", "integer");
        }
        if (NUMBERS.contains(type)) {
            return object("type", "number");
        }
        if (type == boolean.class || type == Boolean.class) {
            return object("type", "boolean");
        }
        if (type.isEnum()) {
            List<String> names = new ArrayList<>();
            for (Object constant : type.getEnumConstants()) {
                names.add(((Enum<?>) constant).name());
            }
            return object("type", STRING, "enum", names);
        }
        if (type == LocalDate.class) {
            return object("type", STRING, FORMAT, "date");
        }
        if (type == LocalTime.class) {
            return object("type", STRING, FORMAT, "time");
        }
        if (DATE_TIMES.contains(type)) {
            return object("type", STRING, FORMAT, DATE_TIME);
        }
        if (type == UUID.class) {
            return object("type", STRING, FORMAT, "uuid");
        }
        return null; // NOSONAR java:S1168 - null says "unsupported"; an empty map is a schema that accepts anything
    }

    /**
     * {@code json}, a value of {@link Json#parse}, as a {@code type}: the exact wrapper of a primitive, so that a
     * method handle or a reflective call unboxes it.
     *
     * @param name the parameter or property it is for, which a refusal names
     * @throws ArgumentException when it does not convert
     */
    static Object fromJson(Class<?> type, Object json, String name) throws ArgumentException {
        if (json == null) {
            if (type.isPrimitive()) {
                throw new ArgumentException(name, "null is not allowed for " + type.getName());
            }
            return null;
        }
        if (type == String.class) {
            return text(json, name);
        }
        if (type == char.class || type == Character.class) {
            return character(json, name);
        }
        if (INTEGERS.contains(type)) {
            return integer(type, json, name);
        }
        if (NUMBERS.contains(type)) {
            return decimal(type, json, name);
        }
        if (type == boolean.class || type == Boolean.class) {
            if (json instanceof Boolean flag) {
                return flag;
            }
            throw new ArgumentException(name, "not a boolean");
        }
        if (type.isEnum()) {
            return constant(type, json, name);
        }
        return timeOrUuid(type, json, name);
    }

    private static Character character(Object json, String name) throws ArgumentException {
        String text = text(json, name);
        if (text.length() != 1) {
            throw new ArgumentException(name, "not one character");
        }
        return text.charAt(0);
    }

    /** A {@code double}, a {@code float} or a {@code BigDecimal}; one past the range of its type refused. */
    private static Object decimal(Class<?> type, Object json, String name) throws ArgumentException {
        if (type == double.class || type == Double.class) {
            double value = number(json, name, NOT_A_NUMBER).doubleValue();
            if (Double.isInfinite(value)) {
                throw outOfRange(type, name);
            }
            return value;
        }
        if (type == float.class || type == Float.class) {
            float value = number(json, name, NOT_A_NUMBER).floatValue();
            if (Float.isInfinite(value)) {
                throw outOfRange(type, name);
            }
            return value;
        }
        return number(json, name, NOT_A_NUMBER);
    }

    /** The constant of the enum {@code type} named {@code json}. */
    private static Object constant(Class<?> type, Object json, String name) throws ArgumentException {
        String text = text(json, name);
        for (Object constant : type.getEnumConstants()) {
            if (((Enum<?>) constant).name().equals(text)) {
                return constant;
            }
        }
        throw new ArgumentException(name, "no constant " + Failures.cut(text, 60) + " in " + type.getSimpleName());
    }

    /** A {@code java.time} value from its ISO text, or a {@code UUID}; any other type is not supported. */
    private static Object timeOrUuid(Class<?> type, Object json, String name) throws ArgumentException {
        if (type == LocalDate.class) {
            return time(json, name, "date", LocalDate::parse);
        }
        if (type == LocalTime.class) {
            return time(json, name, "time", LocalTime::parse);
        }
        if (type == LocalDateTime.class) {
            return time(json, name, DATE_TIME, LocalDateTime::parse);
        }
        if (type == Instant.class) {
            return time(json, name, DATE_TIME, Instant::parse);
        }
        if (type == OffsetDateTime.class) {
            return time(json, name, DATE_TIME, OffsetDateTime::parse);
        }
        if (type == ZonedDateTime.class) {
            return time(json, name, DATE_TIME, ZonedDateTime::parse);
        }
        if (type == UUID.class) {
            try {
                return UUID.fromString(text(json, name));
            } catch (IllegalArgumentException _) {
                throw new ArgumentException(name, "not a UUID");
            }
        }
        throw new ArgumentException(name, type.getSimpleName() + " is not supported");
    }

    /**
     * {@code text}, a field of a CSV file (CSV spec §4, §5), as a {@code type}: read as the JSON value the page would
     * send for it — a number from its text ({@code new BigDecimal}), exactly {@code true} or {@code false} as a
     * boolean, anything else as a string, never trimmed — then converted as {@link #fromJson} does, its refusals
     * included. {@code null}, an empty unquoted field, stays {@code null}; a primitive refuses it.
     *
     * @param name the column it is for, which a refusal names
     * @throws ArgumentException when it does not convert
     */
    static Object fromText(Class<?> type, String text, String name) throws ArgumentException {
        if (text == null) {
            return fromJson(type, null, name);
        }
        if (INTEGERS.contains(type) || NUMBERS.contains(type)) {
            BigDecimal number;
            try {
                number = new BigDecimal(text);
            } catch (NumberFormatException _) {
                throw new ArgumentException(name, INTEGERS.contains(type) ? "not an integer" : NOT_A_NUMBER);
            }
            return fromJson(type, number, name);
        }
        if (type == boolean.class || type == Boolean.class) {
            return fromJson(type, flagOrText(text), name);
        }
        return fromJson(type, text, name);
    }

    /** Exactly {@code true} or {@code false} as a boolean, anything else as the text itself. */
    private static Object flagOrText(String text) {
        if ("true".equals(text)) {
            return true;
        }
        if ("false".equals(text)) {
            return false;
        }
        return text;
    }

    /**
     * The JSON of a value a method returns (spec §6): {@code null}, a number, a boolean or a string as it is, an enum
     * as its name, a {@code char} as a string, anything else — a {@code java.time} value, a {@code UUID} — as its
     * text; a number JSON cannot hold, such as {@code NaN}, as its text too.
     */
    static Object toJson(Object value) {
        return switch (value) {
            case null -> null;
            case String text -> text;
            case Character c -> String.valueOf(c);
            case Boolean flag -> flag;
            case Double d -> d.isNaN() || d.isInfinite() ? d.toString() : d;
            case Float f -> f.isNaN() || f.isInfinite() ? f.toString() : f;
            case Number number -> number;
            case Enum<?> constant -> constant.name();
            default -> value.toString();
        };
    }

    private static String text(Object json, String name) throws ArgumentException {
        if (json instanceof String text) {
            return text;
        }
        throw new ArgumentException(name, "not a string");
    }

    private static BigDecimal number(Object json, String name, String why) throws ArgumentException {
        if (json instanceof BigDecimal number) {
            return number;
        }
        if (json instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        throw new ArgumentException(name, why);
    }

    private static Object integer(Class<?> type, Object json, String name) throws ArgumentException {
        BigDecimal number = number(json, name, "not an integer");
        if (number.precision() - number.scale() > MAX_DIGITS) {
            throw outOfRange(type, name);
        }
        BigInteger value;
        try {
            value = number.toBigIntegerExact();
        } catch (ArithmeticException _) {
            throw new ArgumentException(name, "not an integer");
        }
        try {
            if (type == int.class || type == Integer.class) {
                return value.intValueExact();
            }
            if (type == long.class || type == Long.class) {
                return value.longValueExact();
            }
            if (type == short.class || type == Short.class) {
                return value.shortValueExact();
            }
            if (type == byte.class || type == Byte.class) {
                return value.byteValueExact();
            }
            return value;
        } catch (ArithmeticException _) {
            throw outOfRange(type, name);
        }
    }

    private static ArgumentException outOfRange(Class<?> type, String name) {
        String shown = type.isPrimitive() ? type.getName() : PRIMITIVES.getOrDefault(type, type.getSimpleName());
        return new ArgumentException(name, "out of range for " + shown);
    }

    private static Object time(Object json, String name, String what, Function<String, Object> parse)
            throws ArgumentException {
        try {
            return parse.apply(text(json, name));
        } catch (DateTimeParseException _) {
            throw new ArgumentException(name, "not an ISO " + what);
        }
    }
}
