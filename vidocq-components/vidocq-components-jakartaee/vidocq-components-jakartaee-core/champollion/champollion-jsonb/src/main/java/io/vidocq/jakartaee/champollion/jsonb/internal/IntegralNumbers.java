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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import io.vidocq.jakartaee.champollion.jsonp.internal.ChampollionJsonParser;
import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonParser;

import java.math.BigDecimal;

/**
 * The number a parser is on, read into an integral type only when that type holds it exactly (BUG-20261223-70). The
 * accessors of JSON-P keep the low-order bits ({@code getInt()} reads {@code 4294969096} as {@code 1800}) and drop a
 * fraction; JSON-B refuses both with a {@code JsonbException}. A number written with a fraction of zeros or an exponent
 * ({@code 1.0}, {@code 1e2}) is integral, and read.
 *
 * <p>Shared by the runtime readers and the generated ones (through {@code JsonbLeaf}), so the two agree.</p>
 */
public final class IntegralNumbers {

    /** Digits of the integral part past which no {@code long} holds a number. */
    private static final int LONG_DIGITS = 19;

    private IntegralNumbers() {}

    /** The number {@code parser} is on, as an {@code int}. */
    public static int toInt(JsonParser parser) {
        return (int) exact(parser, Integer.MIN_VALUE, Integer.MAX_VALUE, "int");
    }

    /** The number {@code parser} is on, as a {@code long}. */
    public static long toLong(JsonParser parser) {
        return exact(parser, Long.MIN_VALUE, Long.MAX_VALUE, "long");
    }

    /** The number {@code parser} is on, as a {@code short}. */
    public static short toShort(JsonParser parser) {
        return (short) exact(parser, Short.MIN_VALUE, Short.MAX_VALUE, "short");
    }

    /** The number {@code parser} is on, as a {@code byte}. */
    public static byte toByte(JsonParser parser) {
        return (byte) exact(parser, Byte.MIN_VALUE, Byte.MAX_VALUE, "byte");
    }

    private static long exact(JsonParser parser, long min, long max, String type) {
        // Champollion's parser tells when getLong() is exact: no BigDecimal on the common path.
        if (parser instanceof ChampollionJsonParser champollion && champollion.isExactLong()) {
            return inRange(champollion.getLong(), min, max, type);
        }
        return exact(parser.getBigDecimal(), min, max, type);
    }

    /**
     * {@code value} as a {@code long} between {@code min} and {@code max}.
     *
     * @throws JsonbException when {@code value} has a fraction, or is out of that range
     */
    static long exact(BigDecimal value, long min, long max, String type) {
        if (value.scale() > 0 && value.signum() != 0 && value.stripTrailingZeros().scale() > 0) {
            throw new JsonbException("Cannot deserialize " + type + ": " + abbreviated(value)
                    + " is not an integral number");
        }
        // Checked before longValueExact, so that 1e999 is not expanded into all its digits.
        if ((long) value.precision() - value.scale() > LONG_DIGITS) throw outOfRange(abbreviated(value), type);
        long exact;
        try {
            exact = value.longValueExact();
        } catch (ArithmeticException _) {
            throw outOfRange(abbreviated(value), type);
        }
        return inRange(exact, min, max, type);
    }

    /**
     * {@code value}, parsed by a {@code NumberFormat} ({@code Long} or {@code Double}), as a {@code long} between
     * {@code min} and {@code max}: the reader of {@code @JsonbNumberFormat}.
     *
     * @throws JsonbException when {@code value} is not finite, has a fraction, or is out of that range
     */
    static long exact(Number value, long min, long max, String type) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return inRange(value.longValue(), min, max, type);
        }
        if (value instanceof BigDecimal decimal) return exact(decimal, min, max, type);
        double d = value.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) throw outOfRange(String.valueOf(d), type);
        return exact(BigDecimal.valueOf(d), min, max, type);
    }

    private static long inRange(long value, long min, long max, String type) {
        if (value < min || value > max) throw outOfRange(Long.toString(value), type);
        return value;
    }

    private static JsonbException outOfRange(String value, String type) {
        return new JsonbException("Cannot deserialize " + type + ": " + value + " is out of its range");
    }

    /** The number for a message: its first characters when it is long. */
    private static String abbreviated(BigDecimal value) {
        String text = value.toString();
        return text.length() <= 40 ? text : text.substring(0, 40) + "...";
    }
}
