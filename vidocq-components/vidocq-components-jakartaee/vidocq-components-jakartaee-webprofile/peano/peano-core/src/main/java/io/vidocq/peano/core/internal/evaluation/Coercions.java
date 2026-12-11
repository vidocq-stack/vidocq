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
package io.vidocq.peano.core.internal.evaluation;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.function.Supplier;
import jakarta.el.ELException;
import jakarta.el.LambdaExpression;

/** Scalar and array conversions from EL 6.0 section 1.25. */
public final class Coercions {
    /** The system property that bounds a number coerced to {@code BigInteger} or {@code BigDecimal}. */
    static final String MAX_DIGITS_PROPERTY = "peano.maxNumberDigits";
    /** The default of {@link #MAX_DIGITS_PROPERTY}. */
    static final int DEFAULT_MAX_DIGITS = 1000;

    private Coercions() {
    }

    /**
     * Converts a value, preserving null for reference targets except String.
     * An unspecified target type preserves the original value.
     * Supports statically compiled Java platform adapters and registered application
     * functional-interface adapters. Optional providers include registered PropertyEditor conversion.
     *
     * @param value input value
     * @param type target type
     * @param <T> target type
     * @return converted value
     */
    public static <T> T convert(Object value, Class<T> type) {
        return convert(value, type, () -> AccessorCatalog.load(Thread.currentThread().getContextClassLoader()));
    }

    /**
     * Converts a value as {@link #convert(Object, Class)} does, adapting lambdas to application
     * functional interfaces through the given catalog, which is only requested for such a lambda.
     *
     * @param value input value
     * @param type target type
     * @param accessors the accessor catalog of the calling factory (EL-019)
     * @param <T> target type
     * @return converted value
     */
    @SuppressWarnings("unchecked")
    public static <T> T convert(Object value, Class<T> type, Supplier<AccessorCatalog> accessors) {
        if (type == null) return (T) value;
        try {
            return (T) convertValue(value, type, accessors);
        } catch (ELException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new ELException("Cannot coerce to " + type.getTypeName(), error);
        }
    }

    private static Object convertValue(Object value, Class<?> type, Supplier<AccessorCatalog> accessors) {
        if (value == null && !type.isPrimitive() && type != String.class) {
            return null;
        }
        Class<?> boxed = boxed(type);
        if (boxed.isInstance(value)) {
            return value;
        }
        Object adapted = value instanceof LambdaExpression lambda && type.isInterface()
                ? adaptLambda(lambda, type, accessors) : null;
        return adapted != null ? adapted : convertTo(value, type, boxed, accessors);
    }

    /** Converts by target kind, once identity and lambda adaptation did not apply. */
    private static Object convertTo(Object value, Class<?> type, Class<?> boxed, Supplier<AccessorCatalog> accessors) {
        if (boxed == String.class) return stringValue(value);
        if (boxed == Boolean.class) return booleanValue(value, type);
        if (boxed == Character.class) return characterValue(value, type);
        if (Number.class.isAssignableFrom(boxed)) return number(value, boxed);
        if (type.isEnum()) return enumConversion(value, type);
        if (type.isArray()) return arrayValue(value, type, accessors);
        var registered=RegisteredConversions.discover(value,type);
        if (registered.handled()) return registered.value();
        if ("".equals(value) && !type.isPrimitive()) {
            return null;
        }
        throw failure(type);
    }

    private static String stringValue(Object value) {
        if (value == null) return "";
        return value instanceof Enum<?> e ? e.name() : value.toString();
    }

    private static Object adaptLambda(LambdaExpression lambda, Class<?> type, Supplier<AccessorCatalog> accessors) {
        Object standard = StandardFunctionalAdapters.adapt(null,lambda,type);
        return standard != null ? standard : GeneratedAccessorELResolver.adapt(accessors.get(), lambda, type);
    }

    private static Boolean booleanValue(Object value, Class<?> type) {
        if (value == null || "".equals(value)) {
            return false;
        }
        if (value instanceof String text) {
            return Boolean.valueOf(text);
        }
        throw failure(type);
    }

    private static Character characterValue(Object value, Class<?> type) {
        if (value == null || "".equals(value)) {
            return (char) 0;
        }
        if (value instanceof Number number) {
            return (char) number.shortValue();
        }
        if (value instanceof String text) {
            return text.charAt(0);
        }
        throw failure(type);
    }

    private static Enum<?> enumConversion(Object value, Class<?> type) {
        if ("".equals(value)) {
            return null;
        }
        if (value instanceof String text) {
            return enumValue(type, text);
        }
        throw failure(type);
    }

    private static Object arrayValue(Object value, Class<?> type, Supplier<AccessorCatalog> accessors) {
        if (value == null) {
            return null;
        }
        if (!value.getClass().isArray()) {
            throw failure(type);
        }
        int length = Array.getLength(value);
        Class<?> elementType = type.getComponentType();
        Object result = Array.newInstance(elementType, length);
        for (int i = 0; i < length; i++) {
            Array.set(result, i, convert(Array.get(value, i), elementType, accessors));
        }
        return result;
    }

    private static Number number(Object value, Class<?> type) {
        Object input = value == null || "".equals(value) ? Long.valueOf(0L) : value;
        if (input instanceof Character character) {
            input = (short) character.charValue();
        }
        if (input instanceof String text) return parsed(text, type);
        if (input instanceof Number number) return narrowed(number, type);
        throw failure(type);
    }

    private static Number parsed(String text, Class<?> type) {
        if (type == Byte.class) return Byte.valueOf(text);
        if (type == Short.class) return Short.valueOf(text);
        if (type == Integer.class) return Integer.valueOf(text);
        if (type == Long.class) return Long.valueOf(text);
        if (type == Float.class) return Float.valueOf(text);
        if (type == Double.class) return Double.valueOf(text);
        if (type == BigInteger.class) return new BigInteger(bounded(text, type));
        if (type == BigDecimal.class) return scaled(new BigDecimal(bounded(text, type)), type);
        throw failure(type);
    }

    /**
     * The text, once its digits are counted: parsing a text of a million digits costs seconds (BUG-20261210-171).
     * The digits of the exponent are not counted: {@link #scaled} bounds the exponent itself.
     */
    private static String bounded(String text, Class<?> type) {
        int max = maxDigits();
        int digits = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 'e' || c == 'E') break;
            if (Character.digit(c, 10) >= 0 && ++digits > max) throw tooLarge(type, max);
        }
        return text;
    }

    /**
     * The decimal, once its scale is within the bound: {@code 1e1000000000} is a single digit, but adding it to
     * {@code 1}, or making it a {@code BigInteger}, writes a billion digits (BUG-20261210-171).
     */
    private static BigDecimal scaled(BigDecimal decimal, Class<?> type) {
        int max = maxDigits();
        if (Math.abs((long) decimal.scale()) > max) throw tooLarge(type, max);
        return decimal;
    }

    /**
     * The integer part of the decimal, once its digits are counted from its precision and scale. A decimal of no
     * integer digit, between -1 and 1, is zero: {@code toBigInteger} would write all the places of
     * {@code 1e-20000000} first (BUG-20261211-44).
     */
    private static BigInteger integerPart(BigDecimal decimal) {
        int max = maxDigits();
        long integerDigits = (long) decimal.precision() - decimal.scale();
        if (integerDigits <= 0) return BigInteger.ZERO;
        if (integerDigits > max) throw tooLarge(BigInteger.class, max);
        return decimal.toBigInteger();
    }

    /**
     * The bound of {@code peano.maxNumberDigits}: the most digits, and the largest exponent, of a number
     * coerced to {@code BigInteger} or {@code BigDecimal}, and of a {@code BigDecimal} operand. Read at each use, as
     * {@code peano.reflection} is, and once when the engine starts, which an invalid value stops.
     *
     * @throws ELException when the value is not a positive integer
     */
    public static int maxDigits() {
        String value = System.getProperty(MAX_DIGITS_PROPERTY);
        if (value == null) return DEFAULT_MAX_DIGITS;
        int max;
        try {
            max = Integer.parseInt(value.trim());
        } catch (NumberFormatException _) {
            max = 0;
        }
        if (max <= 0) throw new ELException("Invalid " + MAX_DIGITS_PROPERTY + " value; expected a positive integer");
        return max;
    }

    private static ELException tooLarge(Class<?> type, int max) {
        return new ELException("Cannot coerce to " + type.getTypeName() + ": the number has more than " + max
                + " digits or an exponent beyond " + max + " (" + MAX_DIGITS_PROPERTY + ")");
    }

    private static Number narrowed(Number number, Class<?> type) {
        if (type == Byte.class) return number.byteValue();
        if (type == Short.class) return number.shortValue();
        if (type == Integer.class) return number.intValue();
        if (type == Long.class) return number.longValue();
        if (type == Float.class) return number.floatValue();
        if (type == Double.class) return number.doubleValue();
        if (type == BigInteger.class) {
            return number instanceof BigDecimal decimal ? integerPart(decimal)
                    : BigInteger.valueOf(number.longValue());
        }
        if (type == BigDecimal.class) {
            // As the EL coercion rules and the RI (ELArithmetic) do: new BigDecimal(A.doubleValue()), the exact binary value.
            return number instanceof BigInteger integer ? new BigDecimal(integer)
                    : new BigDecimal(number.doubleValue());
        }
        throw failure(type);
    }

    private static Class<?> boxed(Class<?> type) {
        if (type == boolean.class) return Boolean.class;
        if (type == char.class) return Character.class;
        if (type == byte.class) return Byte.class;
        if (type == short.class) return Short.class;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        return type;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Enum<?> enumValue(Class<?> type, String value) {
        return Enum.valueOf((Class) type, value);
    }

    private static ELException failure(Class<?> type) {
        return new ELException("Cannot coerce to " + type.getTypeName());
    }

}

