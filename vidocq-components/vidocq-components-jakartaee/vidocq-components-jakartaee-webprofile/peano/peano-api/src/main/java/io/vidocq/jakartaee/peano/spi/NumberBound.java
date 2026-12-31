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
package io.vidocq.jakartaee.peano.spi;

import java.math.BigDecimal;
import java.math.RoundingMode;
import jakarta.el.ELException;

/**
 * The bound of the system property {@code peano.maxNumberDigits} on {@code BigDecimal} arithmetic, shared by Peano's
 * interpreter and the expressions peano-compiler generates at build time, which run with this module alone. Not meant
 * for applications.
 *
 * <p>An addition or a subtraction writes its operand of the smaller scale again, with as many more digits as the
 * scales of the two operands differ; a division at the scale of its dividend writes as many more digits as its divisor
 * has places, before or after the point. {@code 1e20000000 + 1}, or {@code 1 / 1e-20000000}, writes twenty million
 * digits. These operations refuse to write more than twice the bound, plus the 1074 places of the exact value of a
 * {@code Double}: what two numbers Peano converts can need, a text within the bound and a {@code Double}, whatever the
 * bound. A multiplication writes nothing to align its operands and is not bounded (BUG-20261211-44).</p>
 */
public final class NumberBound {

    /** The system property. */
    public static final String PROPERTY = "peano.maxNumberDigits";
    /** The bound when {@link #PROPERTY} is not set. */
    public static final int DEFAULT_MAX_DIGITS = 1000;
    /** The most places of the exact value of a {@code Double}: those of {@code Double.MIN_VALUE}. */
    private static final int DOUBLE_PLACES = 1074;

    private NumberBound() {
    }

    /**
     * The value of {@link #PROPERTY}, or {@link #DEFAULT_MAX_DIGITS}: the most digits, and the largest exponent, of a
     * number Peano converts to {@code BigInteger} or {@code BigDecimal}. Read at each use.
     *
     * @throws ELException when the value is not a positive integer
     */
    public static int maxDigits() {
        String value = System.getProperty(PROPERTY);
        if (value == null) return DEFAULT_MAX_DIGITS;
        int max;
        try {
            max = Integer.parseInt(value.trim());
        } catch (NumberFormatException _) {
            max = 0;
        }
        if (max <= 0) throw new ELException("Invalid " + PROPERTY + " value; expected a positive integer");
        return max;
    }

    /**
     * {@code augend + addend}.
     *
     * @throws ELException when aligning the operands writes more digits than the bound allows
     */
    public static BigDecimal add(BigDecimal augend, BigDecimal addend) {
        requireAlignment((long) augend.scale() - addend.scale());
        return augend.add(addend);
    }

    /**
     * {@code minuend - subtrahend}.
     *
     * @throws ELException when aligning the operands writes more digits than the bound allows
     */
    public static BigDecimal subtract(BigDecimal minuend, BigDecimal subtrahend) {
        requireAlignment((long) minuend.scale() - subtrahend.scale());
        return minuend.subtract(subtrahend);
    }

    /**
     * {@code dividend / divisor} at the scale of the dividend, rounded half up, as EL 6.0 section 1.7.3 asks.
     *
     * @throws ELException when aligning the operands writes more digits than the bound allows
     */
    public static BigDecimal divide(BigDecimal dividend, BigDecimal divisor) {
        requireAlignment(divisor.scale());
        return dividend.divide(divisor, RoundingMode.HALF_UP);
    }

    private static void requireAlignment(long digits) {
        long limit = 2L * maxDigits() + DOUBLE_PLACES;
        if (Math.abs(digits) > limit) {
            throw new ELException("Cannot compute with java.math.BigDecimal: aligning the operands writes more than "
                    + limit + " digits (twice " + PROPERTY + ", plus the 1074 places of a Double)");
        }
    }
}
