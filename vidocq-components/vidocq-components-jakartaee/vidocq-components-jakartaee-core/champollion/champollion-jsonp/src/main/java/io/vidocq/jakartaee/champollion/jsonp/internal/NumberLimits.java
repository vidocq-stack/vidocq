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
package io.vidocq.jakartaee.champollion.jsonp.internal;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * Bounds on the work a number of an untrusted document can cost (BUG-20261203-18). Two costs are bounded apart:
 * <ul>
 *   <li>the length of a number's text, since {@code new BigDecimal(text)} grows faster than the length;</li>
 *   <li>the scale of a {@code BigDecimal} before it is expanded into all its digits, since a literal of a dozen
 *       characters ({@code 1e1000000000}) names a number of a billion digits.</li>
 * </ul>
 * The scale default matches the length default: a document holds many numbers, so the cost of one expansion must stay
 * in proportion to the characters that ask for it.
 *
 * <p>Each default is raised, or lowered, by a system property of the same name as the constant's value, read when the
 * limit is applied. A system property that is no positive integer is ignored and the default applies; the same value
 * given as a property of a JSON-P factory is refused with an {@code IllegalArgumentException}.</p>
 */
public final class NumberLimits {

    /**
     * The system property, and the property of a {@code JsonParserFactory} or {@code JsonReaderFactory}, that bounds
     * the number of characters of a number.
     */
    public static final String MAX_NUMBER_LENGTH = "io.vidocq.champollion.jsonp.maxNumberLength";

    /** The system property that bounds the absolute scale of a number that is expanded into all its digits. */
    public static final String MAX_BIG_INTEGER_SCALE = "io.vidocq.champollion.jsonp.maxBigIntegerScale";

    /** Default of {@link #MAX_NUMBER_LENGTH}. */
    public static final int DEFAULT_MAX_NUMBER_LENGTH = 1_000;

    /** Default of {@link #MAX_BIG_INTEGER_SCALE}. */
    public static final int DEFAULT_MAX_BIG_INTEGER_SCALE = 1_000;

    private NumberLimits() {}

    /** The longest number text accepted. */
    public static int maxNumberLength() {
        return systemLimit(MAX_NUMBER_LENGTH, DEFAULT_MAX_NUMBER_LENGTH);
    }

    private static int systemLimit(String name, int fallback) {
        Integer value = Integer.getInteger(name);
        return value == null || value <= 0 ? fallback : value;
    }

    /**
     * Refuses to expand {@code value} when its scale is beyond the limit, on either side: a negative scale appends
     * that many zeros, a positive one divides by a power of ten of that size.
     *
     * @throws ArithmeticException when the scale is beyond the limit
     */
    public static void checkScale(BigDecimal value) {
        int max = systemLimit(MAX_BIG_INTEGER_SCALE, DEFAULT_MAX_BIG_INTEGER_SCALE);
        int scale = value.scale();
        if (scale > max || scale < -max) {
            throw new ArithmeticException("Number of scale " + scale + " not expanded: the limit is " + max
                    + " (system property " + MAX_BIG_INTEGER_SCALE + ")");
        }
    }

    /** {@link BigDecimal#toBigInteger()}, after {@link #checkScale} when the number has an integer part. */
    public static BigInteger toBigInteger(BigDecimal value) {
        // Below one in magnitude: the fraction is dropped and nothing is left, whatever the scale.
        if ((long) value.precision() - value.scale() <= 0) return BigInteger.ZERO;
        checkScale(value);
        return value.toBigInteger();
    }

    /** {@link BigDecimal#toBigIntegerExact()}, after {@link #checkScale}. */
    public static BigInteger toBigIntegerExact(BigDecimal value) {
        checkScale(value);
        return value.toBigIntegerExact();
    }
}
