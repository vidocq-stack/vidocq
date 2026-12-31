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
package io.vidocq.jakartaee.cassini.internal;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * What Cassini does with text the client sent (BUG-20261204-01).
 *
 * <p>{@code new BigDecimal(text)} and {@code new BigInteger(text)} grow faster than the length of the text, so every
 * big number read from a request goes through here, which bounds that length: {@value #DEFAULT_MAX_NUMBER_LENGTH}
 * characters, the limit Champollion applies to the numbers of a JSON document. The system property
 * {@value #MAX_NUMBER_LENGTH} raises or lowers it; it is read when the limit is applied, and a value that is no
 * positive integer is ignored.</p>
 *
 * <p>Text the client sent is copied into an exception message or a log line as an {@link #excerpt} only.</p>
 */
public final class RequestText {

    /** The system property that bounds the number of characters of a big number read from a request. */
    static final String MAX_NUMBER_LENGTH = "io.vidocq.cassini.maxNumberLength";

    /** Default of {@link #MAX_NUMBER_LENGTH}. */
    static final int DEFAULT_MAX_NUMBER_LENGTH = 1_000;

    /** The longest text {@link #excerpt} keeps. */
    private static final int MAX_EXCERPT = 200;

    private RequestText() {}

    /** {@code new BigDecimal(text)}, for a text within the limit. */
    static BigDecimal bigDecimal(String text) {
        return new BigDecimal(boundedNumber(text));
    }

    /** {@code new BigInteger(text)}, for a text within the limit. */
    static BigInteger bigInteger(String text) {
        return new BigInteger(boundedNumber(text));
    }

    /**
     * {@code text}, refused beyond the limit as any text that is no number is, so that each caller answers it as it
     * answers those.
     *
     * @throws NumberFormatException when {@code text} is longer than the limit
     */
    private static String boundedNumber(String text) {
        Integer configured = Integer.getInteger(MAX_NUMBER_LENGTH);
        int max = configured == null || configured <= 0 ? DEFAULT_MAX_NUMBER_LENGTH : configured;
        if (text.length() > max) {
            throw new NumberFormatException(
                    "Number longer than " + max + " characters (system property " + MAX_NUMBER_LENGTH + ")");
        }
        return text;
    }

    /**
     * {@code text} on one bounded line: control characters (CR and LF included) become spaces, and the text stops after
     * {@value #MAX_EXCERPT} characters, followed by {@code ...}. {@code null} gives the empty string.
     */
    public static String excerpt(String text) {
        if (text == null) return "";
        int end = Math.min(text.length(), MAX_EXCERPT);
        if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        StringBuilder b = new StringBuilder(end + 3);
        for (int i = 0; i < end; i++) {
            char c = text.charAt(i);
            b.append(Character.isISOControl(c) ? ' ' : c);
        }
        if (text.length() > MAX_EXCERPT) b.append("...");
        return b.toString();
    }
}
