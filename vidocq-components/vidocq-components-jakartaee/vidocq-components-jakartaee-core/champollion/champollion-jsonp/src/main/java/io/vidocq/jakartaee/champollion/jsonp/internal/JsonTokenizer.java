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

/**
 * Abstract pull-based JSON tokenizer, strict RFC 8259.
 *
 * <p>P10.2 — each final subclass duplicates {@link #next()} and its helpers so
 * HotSpot can statically inline {@code read()}/{@code peekRead()} (monomorphic
 * because they are called <em>within</em> a single final class). Only the
 * character-by-character reading of a number is shared here.</p>
 *
 * <p>P12 — lazy pending value. After {@link #next()} returns
 * {@link JsonToken#STRING} or {@link JsonToken#NUMBER}, the scalar value is
 * <em>not</em> materialized: the tokenizer records it either as a range into
 * the source buffer ({@code valStart}/{@code valLen}) or, when escapes or a
 * buffer boundary were involved, as a copy in the shared {@code buffer}
 * scratch ({@code valScratch}). {@link #currentString()},
 * {@link #currentBigDecimal()}, {@link #currentIntegral()} and
 * {@link #currentLong()} materialize on demand (the String is cached).</p>
 *
 * <p><b>Pending-value contract</b>: the value stays readable until the next
 * {@code STRING}/{@code NUMBER} token scan begins — scanning separators,
 * keywords or whitespace (including across a {@code Reader} refill, which
 * promotes a live range into the scratch) never invalidates it. This matches
 * the parser's look-ahead behaviour: {@code hasNext()} may scan separator
 * tokens ahead of an unread value.</p>
 *
 * <p>No {@code synchronized}, no {@code ThreadLocal} —
 * virtual-thread-friendly.</p>
 */
public abstract class JsonTokenizer {

    static final int NO_PEEK = -2;

    /** Shared scratch: slow-path value accumulator and refill-promotion target. */
    protected final StringBuilder buffer = new StringBuilder(64);

    /** Pre-read character (for 1-char lookahead), or {@code -2} if none. */
    protected int peek = NO_PEEK;
    protected long line = 1;
    protected long column = 0;
    protected long offset = 0;

    /** Pending value range start in the subclass source, or -1 if none/scratch. */
    protected int valStart = -1;
    /** Pending value length (range and scratch modes alike). */
    protected int valLen;
    /** True when the pending value lives in {@link #buffer} (escapes, refill promotion). */
    protected boolean valScratch;
    /** Cached materialization of the pending value, or null. */
    protected String valMaterialized;

    /** Longest number literal accepted, in characters (BUG-20261203-18). */
    private int maxNumberLength = NumberLimits.maxNumberLength();

    JsonTokenizer() {}

    final void maxNumberLength(int max) {
        this.maxNumberLength = max;
    }

    /** Refuses a number literal of {@code length} characters when it is beyond the limit. */
    protected final void checkNumberLength(int length) {
        if (length > maxNumberLength) {
            throw error("JSON number longer than " + maxNumberLength + " characters (property "
                    + NumberLimits.MAX_NUMBER_LENGTH + ")");
        }
    }

    /** The result of a number scan over the source when the characters are no JSON number. */
    static final int INVALID_NUMBER = -1;

    /** Consumes and tracks the next character of the source; {@code -1} at its end. */
    abstract int read();

    /** The next character of the source, held in {@link #peek}; {@code -1} at its end. */
    abstract int peekRead();

    /** Consumes and tracks the character held in {@link #peek}. */
    final int consumePeek() {
        int c = peek;
        peek = NO_PEEK;
        track(c);
        return c;
    }

    static boolean isDigit(int c) {
        return c >= '0' && c <= '9';
    }

    /** True for a character a JSON number is written with, wherever it stands. */
    static boolean isNumberChar(int c) {
        return isDigit(c) || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-';
    }

    /**
     * Records the number literal scanned in the source, from {@code start} to {@code end}, as the pending value.
     * Its characters from {@code position} on are tracked here: those before it were by {@link #read()}. A number
     * holds no line break.
     */
    final void numberRange(int start, int end, int position) {
        checkNumberLength(end - start);
        int consumed = end - position;
        offset += consumed;
        column += consumed;
        valueRange(start, end - start);
    }

    /**
     * Reads the number literal starting with {@code first} one character at a time into {@link #buffer}: the way
     * for a literal that is not scanned in the source, and the one that words the errors precisely. Shared by the
     * subclasses, unlike their scans: it is not their usual path.
     */
    final JsonToken accumulateNumber(int first) {
        valueScratchStart();
        appendNumberChar(first);
        accumulateInteger(first);
        accumulateFraction();
        accumulateExponent();
        // As for a literal that stands whole in the buffer: one more number character makes the run invalid.
        int next = peekRead();
        if (isNumberChar(next)) {
            throw error("Invalid JSON number, followed by " + describe(next));
        }
        valueScratchEnd();
        return JsonToken.NUMBER;
    }

    private void accumulateInteger(int first) {
        int leading = first == '-' ? accumulateDigitAfterMinus() : first;
        if (leading != '0') {
            accumulateDigits();
        } else if (isDigit(peekRead())) {
            throw error("Leading zeros are not allowed in JSON numbers");
        }
    }

    private int accumulateDigitAfterMinus() {
        int c = read();
        if (c == -1) throw error("Unexpected end after '-'");
        accumulateRequiredDigit(c, "after '-'");
        return c;
    }

    private void accumulateFraction() {
        if (peekRead() != '.') return;
        appendNumberChar(consumePeek());
        accumulateRequiredDigit(read(), "after '.'");
        accumulateDigits();
    }

    private void accumulateExponent() {
        int marker = peekRead();
        if (marker != 'e' && marker != 'E') return;
        appendNumberChar(consumePeek());
        int sign = peekRead();
        if (sign == '+' || sign == '-') appendNumberChar(consumePeek());
        accumulateRequiredDigit(read(), "in exponent");
        accumulateDigits();
    }

    private void accumulateRequiredDigit(int c, String where) {
        if (!isDigit(c)) throw error("Expected digit " + where + ", got " + describe(c));
        appendNumberChar(c);
    }

    private void accumulateDigits() {
        while (isDigit(peekRead())) {
            appendNumberChar(consumePeek());
        }
    }

    /** Adds {@code c} to the number literal accumulating in {@link #buffer}, within the limit. */
    private void appendNumberChar(int c) {
        buffer.append((char) c);
        checkNumberLength(buffer.length());
    }

    /** Reads the next token. RFC 8259 §2 whitespace is skipped. */
    public abstract JsonToken next();

    /** Closes the underlying source (Reader). No-op in String mode. */
    abstract void close();

    public final long line() { return line; }
    public final long column() { return column; }
    public final long offset() { return offset; }

    /** Char {@code i} of the pending value range in the subclass source. */
    protected abstract char rangeChar(int i);

    /** Materializes the pending value range from the subclass source. */
    protected abstract String materializeRange();

    /** {@code BigDecimal} straight from the pending value range (no String). */
    protected abstract BigDecimal rangeBigDecimal();

    /** Materializes (and caches) the pending scalar value. */
    public final String currentString() {
        String m = valMaterialized;
        if (m == null) {
            m = valScratch ? buffer.toString() : materializeRange();
            valMaterialized = m;
        }
        return m;
    }

    /** True when the pending number literal has no fraction and no exponent. */
    public final boolean currentIntegral() {
        for (int i = 0; i < valLen; i++) {
            char c = valueChar(i);
            if (c == '.' || c == 'e' || c == 'E') return false;
        }
        return true;
    }

    /**
     * Pending number as {@code BigDecimal} — no String on the range fast path.
     *
     * @throws jakarta.json.stream.JsonParsingException when its exponent is beyond what a {@code BigDecimal} holds
     *         ({@code 1e99999999999}), instead of the {@code NumberFormatException} of {@code BigDecimal}
     *         (BUG-20261210-107)
     */
    public final BigDecimal currentBigDecimal() {
        try {
            if (valMaterialized != null) return new BigDecimal(valMaterialized);
            if (valScratch) return new BigDecimal(currentString());
            return rangeBigDecimal();
        } catch (NumberFormatException e) {
            throw error("JSON number out of the range of BigDecimal: " + abbreviatedNumber(), e);
        }
    }

    /**
     * Pending number as a value of the object model. A number whose exponent may be beyond what a {@code BigDecimal}
     * holds is converted once here, so that the reading of the document fails where the number is, not every later
     * use of the value.
     */
    final ChampollionJsonNumber currentJsonNumber() {
        String literal = currentString();
        if (ChampollionJsonNumber.mayBeOutOfRange(literal)) currentBigDecimal();
        return ChampollionJsonNumber.of(literal);
    }

    /** The pending number for a message: its first characters when it is long. */
    private String abbreviatedNumber() {
        String literal = currentString();
        return literal.length() <= 40 ? literal : literal.substring(0, 40) + "...";
    }

    /**
     * Pending number as {@code long}: direct digit parse when integral and at
     * most 18 digits, otherwise {@code currentBigDecimal().longValue()} (same
     * low-order-bits semantics as the spec accessors).
     */
    public final long currentLong() {
        if (!currentIntegral()) return currentBigDecimal().longValue();
        boolean neg = valueChar(0) == '-';
        int i = neg ? 1 : 0;
        if (valLen - i > 18) return currentBigDecimal().longValue();
        long v = 0;
        for (; i < valLen; i++) {
            v = v * 10 + (valueChar(i) - '0');
        }
        return neg ? -v : v;
    }

    /**
     * True when {@link #currentLong()} is the exact value of the pending number: an integral literal of at most 18
     * digits, which {@code currentLong()} parses without losing a bit.
     */
    public final boolean currentLongIsExact() {
        if (!currentIntegral()) return false;
        int digits = valueChar(0) == '-' ? valLen - 1 : valLen;
        return digits <= 18;
    }

    private char valueChar(int i) {
        if (valMaterialized != null) return valMaterialized.charAt(i);
        return valScratch ? buffer.charAt(i) : rangeChar(i);
    }

    /** Longest key kept by {@link #currentKey}: longer ones are rare and would pin memory. */
    static final int MAX_KEPT_KEY = 32;

    /**
     * The pending value read as a member name: when the same name, unescaped and short, was read before into
     * {@code kept}, that string, otherwise a new one, kept for next time. {@code kept} has a power-of-two length;
     * a name replaces the one that shared its slot.
     */
    public final String currentKey(String[] kept) {
        if (valMaterialized != null) return valMaterialized;
        if (valScratch || valLen > MAX_KEPT_KEY) return currentString();
        int h = 0;
        for (int i = 0; i < valLen; i++) h = 31 * h + rangeChar(i);
        int slot = (h ^ (h >>> 16)) & (kept.length - 1);
        String key = kept[slot];
        if (key == null || !rangeEquals(key)) {
            key = materializeRange();
            kept[slot] = key;
        }
        valMaterialized = key;
        return key;
    }

    /** True when the pending value range holds the characters of {@code s}. */
    private boolean rangeEquals(String s) {
        if (s.length() != valLen) return false;
        for (int i = 0; i < valLen; i++) {
            if (rangeChar(i) != s.charAt(i)) return false;
        }
        return true;
    }

    /** Back to the state of a new tokenizer, for a subclass that reads a new source. */
    protected final void restart() {
        buffer.setLength(0);
        peek = NO_PEEK;
        line = 1;
        column = 0;
        offset = 0;
        valStart = -1;
        valLen = 0;
        valScratch = false;
        valMaterialized = null;
    }

    /** Registers a freshly scanned value as a source range. */
    protected final void valueRange(int start, int len) {
        valStart = start;
        valLen = len;
        valScratch = false;
        valMaterialized = null;
    }

    /** Starts a slow-path scan: the value accumulates in {@link #buffer}. */
    protected final void valueScratchStart() {
        buffer.setLength(0);
        valStart = -1;
        valScratch = true;
        valMaterialized = null;
    }

    /** Ends a slow-path scan ({@link #buffer} holds the full value). */
    protected final void valueScratchEnd() {
        valLen = buffer.length();
    }

    protected final void track(int c) {
        if (c == -1) return;
        offset++;
        if (c == '\n') {
            line++;
            column = 0;
        } else {
            column++;
        }
    }

    protected final jakarta.json.stream.JsonParsingException error(String message) {
        return error(message, null);
    }

    private jakarta.json.stream.JsonParsingException error(String message, Throwable cause) {
        return new jakarta.json.stream.JsonParsingException(
                message + " (at line " + line + ", column " + column + ", offset " + offset + ")", cause,
                new SimpleLocation(line, column, offset));
    }

    private record SimpleLocation(long line, long column, long offset) implements jakarta.json.stream.JsonLocation {
        @Override public long getLineNumber() { return line; }
        @Override public long getColumnNumber() { return column; }
        @Override public long getStreamOffset() { return offset; }
    }

    protected static String describe(int c) {
        if (c == -1) return "<EOF>";
        if (c >= 0x20 && c < 0x7F) return "'" + (char) c + "'";
        return String.format("U+%04X", c);
    }

    protected static int hexDigit(int c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return 10 + c - 'a';
        if (c >= 'A' && c <= 'F') return 10 + c - 'A';
        return -1;
    }
}
