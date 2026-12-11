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

import static org.junit.jupiter.api.Assertions.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import io.vidocq.peano.core.internal.PeanoExpressionFactory;
import jakarta.el.ELException;
import jakarta.el.ELProcessor;
import org.junit.jupiter.api.Test;

/**
 * A text or a {@code BigDecimal} coerced to {@code BigInteger} or {@code BigDecimal} has a bound:
 * {@code peano.maxNumberDigits}, 1000 by default (BUG-20261210-171). Without it, {@code "1e1000000000"}
 * coerced to {@code BigInteger}, or added to a {@code BigDecimal}, builds a number of a billion digits.
 */
class BigNumberBoundsTest {
    private static final String PROPERTY = "peano.maxNumberDigits";

    @Test
    void aTextOfMoreDigitsThanTheBoundIsRefused() {
        String thousand = "9".repeat(1000);
        assertEquals(new BigInteger(thousand), Coercions.convert(thousand, BigInteger.class));
        assertEquals(new BigDecimal("-" + thousand), Coercions.convert("-" + thousand, BigDecimal.class));
        String tooLong = thousand + "9";
        String tooLongFraction = "0." + tooLong;
        String leadingZeros = "0".repeat(1001) + "1";
        var refused = assertThrows(ELException.class, () -> Coercions.convert(tooLong, BigInteger.class));
        assertTrue(refused.getMessage().contains(PROPERTY), refused.getMessage());
        assertThrows(ELException.class, () -> Coercions.convert(tooLongFraction, BigDecimal.class));
        assertThrows(ELException.class, () -> Coercions.convert(leadingZeros, BigInteger.class));
    }

    @Test
    void aDecimalExponentBeyondTheBoundIsRefused() {
        assertEquals(new BigDecimal("1e1000"), Coercions.convert("1e1000", BigDecimal.class));
        assertEquals(new BigDecimal("1e-1000"), Coercions.convert("1E-1000", BigDecimal.class));
        var refused = assertThrows(ELException.class, () -> Coercions.convert("1e1001", BigDecimal.class));
        assertTrue(refused.getMessage().contains(PROPERTY), refused.getMessage());
        assertThrows(ELException.class, () -> Coercions.convert("1e-1001", BigDecimal.class));
        assertThrows(ELException.class, () -> Coercions.convert("1e1000000000", BigDecimal.class));
    }

    @Test
    void aDecimalWithMoreIntegerDigitsThanTheBoundDoesNotBecomeABigInteger() {
        assertEquals(BigInteger.TEN.pow(999), Coercions.convert(new BigDecimal("1e999"), BigInteger.class));
        var huge = new BigDecimal("1e5000");
        var justBeyond = new BigDecimal("1e1000");
        var negative = new BigDecimal("-1.5e1000");
        var refused = assertThrows(ELException.class, () -> Coercions.convert(huge, BigInteger.class));
        assertTrue(refused.getMessage().contains(PROPERTY), refused.getMessage());
        assertThrows(ELException.class, () -> Coercions.convert(justBeyond, BigInteger.class));
        assertThrows(ELException.class, () -> Coercions.convert(negative, BigInteger.class));
        // A double becomes BigInteger.valueOf(A.longValue()), and BigDecimal its exact binary value: never bounded.
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE), Coercions.convert(Double.MAX_VALUE, BigInteger.class));
        assertEquals(new BigDecimal(Double.MIN_VALUE), Coercions.convert(Double.MIN_VALUE, BigDecimal.class));
    }

    @Test
    void anExpressionAddingAHugeTextToADecimalFailsWithAnELException() {
        var processor = new ELProcessor();
        processor.defineBean("price", new BigDecimal("12.50"));
        processor.defineBean("input", "1e5000");
        assertThrows(ELException.class, () -> processor.eval("price + input"));
        processor.defineBean("input", "1e-5000");
        assertThrows(ELException.class, () -> processor.eval("price - input"));
        processor.defineBean("input", "2.5");
        assertEquals(new BigDecimal("15.00"), processor.eval("price + input"));
    }

    /**
     * A decimal between -1 and 1 has no integer digit, whatever its scale: {@code 1e-20000000} becomes zero at once,
     * where {@code toBigInteger} wrote its twenty million places first (BUG-20261211-44).
     */
    @Test
    void aDecimalOfNoIntegerDigitBecomesZeroWithoutWritingItsPlaces() {
        var tiny = new BigDecimal("1e-20000000");
        var negative = new BigDecimal("-9.99e-50000000");
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            assertEquals(BigInteger.ZERO, Coercions.convert(tiny, BigInteger.class));
            assertEquals(BigInteger.ZERO, Coercions.convert(negative, BigInteger.class));
        });
        assertEquals(BigInteger.ZERO, Coercions.convert(new BigDecimal("0.999"), BigInteger.class));
        assertEquals(BigInteger.ZERO, Coercions.convert(new BigDecimal("-0.5"), BigInteger.class));
        assertEquals(BigInteger.ONE, Coercions.convert(new BigDecimal("1.5"), BigInteger.class));
    }

    /**
     * A {@code BigDecimal} that did not come from a text, a bean property for instance, has the same bound as an
     * operand: {@code 1e20000000 + 1} wrote twenty million digits (BUG-20261211-44).
     */
    @Test
    void aDecimalOperandWithAnExponentBeyondTheBoundIsRefused() {
        var processor = new ELProcessor();
        processor.defineBean("huge", new BigDecimal("1e20000000"));
        processor.defineBean("tiny", new BigDecimal("1e-20000000"));
        processor.defineBean("big", new BigDecimal("1e1000"));
        processor.defineBean("small", new BigDecimal("1e-1000"));
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            for (String expression : new String[] {"huge + 1", "1 - tiny", "huge * 2", "3 / tiny", "tiny / 3"}) {
                var refused = assertThrows(ELException.class, () -> processor.eval(expression), expression);
                assertTrue(refused.getMessage().contains(PROPERTY), refused.getMessage());
            }
        });
        assertEquals(new BigDecimal("1e1000").add(BigDecimal.ONE), processor.eval("big + 1"));
        assertEquals(BigDecimal.ONE.subtract(new BigDecimal("1e-1000")), processor.eval("1 - small"));
        assertEquals(new BigDecimal("2e1000"), processor.eval("big * 2"));
        // The quotient keeps the scale of the dividend: 5e-1001 rounds half up to 1e-1000.
        assertEquals(new BigDecimal("1e-1000"), processor.eval("small / 2"));
    }

    @Test
    void anInvalidBoundStopsTheEngine() {
        String previous = System.getProperty(PROPERTY);
        try {
            for (String invalid : new String[] {"0", "-1", "many", ""}) {
                System.setProperty(PROPERTY, invalid);
                var refused = assertThrows(ELException.class, PeanoExpressionFactory::new, invalid);
                assertEquals("Invalid peano.maxNumberDigits value; expected a positive integer", refused.getMessage());
            }
            System.setProperty(PROPERTY, " 5000 ");
            assertDoesNotThrow(PeanoExpressionFactory::new);
        } finally {
            if (previous == null) System.clearProperty(PROPERTY);
            else System.setProperty(PROPERTY, previous);
        }
    }

    @Test
    void theBoundIsASystemProperty() {
        String previous = System.getProperty(PROPERTY);
        try {
            System.setProperty(PROPERTY, "5");
            assertEquals(new BigInteger("99999"), Coercions.convert("99999", BigInteger.class));
            assertThrows(ELException.class, () -> Coercions.convert("100000", BigInteger.class));
            assertThrows(ELException.class, () -> Coercions.convert("1e6", BigDecimal.class));
            var sixDigits = new BigDecimal("1e5");
            assertThrows(ELException.class, () -> Coercions.convert(sixDigits, BigInteger.class));
            System.setProperty(PROPERTY, "5000");
            assertEquals(BigInteger.TEN.pow(1000), Coercions.convert(new BigDecimal("1e1000"), BigInteger.class));
            for (String invalid : new String[] {"0", "-1", "many", ""}) {
                System.setProperty(PROPERTY, invalid);
                var refused = assertThrows(ELException.class, () -> Coercions.convert("1", BigInteger.class));
                assertEquals("Invalid peano.maxNumberDigits value; expected a positive integer", refused.getMessage());
            }
            // The bound applies to BigInteger and BigDecimal only.
            assertEquals(1L, Coercions.convert("1", Long.class));
        } finally {
            if (previous == null) System.clearProperty(PROPERTY);
            else System.setProperty(PROPERTY, previous);
        }
    }
}
