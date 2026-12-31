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

import jakarta.json.stream.JsonParsingException;

import java.math.BigDecimal;

/**
 * RFC 8259 fast-path JSON tokenizer that reads a {@link String} directly via
 * {@link String#charAt} (P10.1). No {@code Reader}, no intermediate {@code char[]}
 * — saves about 1 KB of allocations per {@code fromJson(String)} and avoids
 * {@code String.getChars} copying.
 *
 * <p>P10.2 — {@link #next()} and all helpers are duplicated locally (not in the
 * abstract parent) so calls to {@link #read()} / {@link #peekRead()} remain
 * statically resolved in this final class, making them HotSpot-inlineable without
 * virtual dispatch.</p>
 *
 * <p>P12 — lazy pending value: scalar scans record a range into {@code src}
 * (immutable — no promotion ever needed) or accumulate into the scratch when
 * escapes are involved. Strings and numbers are scanned in-source in tight
 * loops with bulk position tracking, mirroring the Reader-mode P11 fast
 * paths. See the contract on {@link JsonTokenizer}.</p>
 */
// java:S3776 on readString (P12): in-source fast path and per-character slow path kept in one method on the hot path of every parse, the string range recorded without allocation; a split needs a JMH run recorded in BENCH.md
@SuppressWarnings("java:S3776")
public final class JsonStringTokenizer extends JsonTokenizer {

    private String src;
    private int srcLen;
    private int srcPos = 0;

    public JsonStringTokenizer(String src) {
        if (src == null) throw new IllegalArgumentException("src is null");
        this.src = src;
        this.srcLen = src.length();
    }

    /** Reads {@code src} from its start, as a new tokenizer would: a kept parser reuses its tokenizer. */
    void reset(String src) {
        if (src == null) throw new IllegalArgumentException("src is null");
        this.src = src;
        this.srcLen = src.length();
        this.srcPos = 0;
        restart();
    }

    @Override
    void close() { /* no-op: nothing to close */ }

    @Override
    protected char rangeChar(int i) {
        return src.charAt(valStart + i);
    }

    @Override
    protected String materializeRange() {
        return src.substring(valStart, valStart + valLen);
    }

    @Override
    protected BigDecimal rangeBigDecimal() {
        // String mode: BigDecimal lacks a CharSequence-range constructor, so
        // materialize (and cache) the literal, small for sane numbers.
        return new BigDecimal(currentString());
    }

    @Override
    int read() {
        if (peek != NO_PEEK) {
            int c = peek;
            peek = NO_PEEK;
            track(c);
            return c;
        }
        if (srcPos >= srcLen) return -1;
        int c = src.charAt(srcPos++);
        track(c);
        return c;
    }

    @Override
    int peekRead() {
        if (peek != NO_PEEK) return peek;
        if (srcPos >= srcLen) { peek = -1; return -1; }
        peek = src.charAt(srcPos++);
        return peek;
    }

    @Override
    public JsonToken next() {
        int c = skipWhitespace();
        return switch (c) {
            case -1 -> JsonToken.EOF;
            case '{' -> JsonToken.START_OBJECT;
            case '}' -> JsonToken.END_OBJECT;
            case '[' -> JsonToken.START_ARRAY;
            case ']' -> JsonToken.END_ARRAY;
            case ':' -> JsonToken.NAME_SEPARATOR;
            case ',' -> JsonToken.VALUE_SEPARATOR;
            case '"' -> readString();
            case 't' -> readKeyword("true", JsonToken.TRUE);
            case 'f' -> readKeyword("false", JsonToken.FALSE);
            case 'n' -> readKeyword("null", JsonToken.NULL);
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) {
                    yield readNumber(c);
                }
                throw error("Unexpected character: " + describe(c));
            }
        };
    }

    /** P12 — in-source scan with inlined position tracking (Reader P11 mirror). */
    private int skipWhitespace() {
        if (peek != NO_PEEK) {
            int c = consumePeek();
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return c;
        }
        while (srcPos < srcLen) {
            char ch = src.charAt(srcPos++);
            offset++;
            if (ch == '\n') {
                line++;
                column = 0;
            } else {
                column++;
                if (ch != ' ' && ch != '\t' && ch != '\r') return ch;
            }
        }
        return -1;
    }

    private JsonToken readKeyword(String expected, JsonToken token) {
        for (int i = 1; i < expected.length(); i++) {
            int c = read();
            if (c != expected.charAt(i)) {
                throw error("Expected '" + expected + "', mismatch at character " + (i + 1));
            }
        }
        return token;
    }

    /**
     * P12 — in-source fast path: scans {@code src} directly until the closing
     * quote; an escape-free string is recorded as a source range — zero
     * allocation until {@code currentString()} is actually called. Strings
     * cannot contain raw newlines, so position tracking is bulk-applied.
     * Escapes fall back to the per-char loop, accumulating in the scratch.
     */
    private JsonToken readString() {
        if (peek == NO_PEEK) {
            int start = srcPos;
            int p = start;
            int end = srcLen;
            while (p < end) {
                char ch = src.charAt(p);
                if (ch == '"') {
                    int consumed = p - start + 1;
                    offset += consumed;
                    column += consumed;
                    srcPos = p + 1;
                    valueRange(start, p - start);
                    return JsonToken.STRING;
                }
                if (ch == '\\' || ch < 0x20) break;
                p++;
            }
            // Slow path: keep the already-scanned clean prefix.
            valueScratchStart();
            buffer.append(src, start, p);
            offset += p - start;
            column += p - start;
            srcPos = p;
        } else {
            valueScratchStart();
        }
        while (true) {
            int c = read();
            if (c == -1) throw error("Unterminated string literal");
            if (c == '"') {
                valueScratchEnd();
                return JsonToken.STRING;
            }
            if (c == '\\') { buffer.append(readEscape()); continue; }
            if (c < 0x20) {
                throw error("Unescaped control character U+" + String.format("%04X", c) + " in string");
            }
            buffer.append((char) c);
        }
    }

    private char readEscape() {
        int c = read();
        return switch (c) {
            case '"' -> '"';
            case '\\' -> '\\';
            case '/' -> '/';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> readUnicodeEscape();
            case -1 -> throw error("Unterminated escape sequence");
            default -> throw error("Invalid escape character: " + describe(c));
        };
    }

    private char readUnicodeEscape() {
        int code = 0;
        for (int i = 0; i < 4; i++) {
            int c = read();
            if (c == -1) throw error("Unterminated unicode escape");
            int d = hexDigit(c);
            if (d < 0) throw error("Invalid hex digit in unicode escape: " + describe(c));
            code = (code << 4) | d;
        }
        return (char) code;
    }

    /**
     * P12/P13 — in-source fast path: the literal is scanned by RFC 8259 §6
     * grammar phases (int / frac / exp) in a SINGLE pass and recorded as a
     * source range (end-of-input is a legal terminator in String mode).
     * {@link #accumulateNumber} only remains for the pending-peek case.
     */
    private JsonToken readNumber(int first) {
        // 'first' always comes from src when no peek is pending: read() took
        // it at src.charAt(srcPos - 1).
        if (peek == NO_PEEK && srcPos > 0 && src.charAt(srcPos - 1) == first) {
            int start = srcPos - 1;
            int end = scanNumber(first);
            if (end == INVALID_NUMBER) throw invalidNumber(start);
            numberRange(start, end, srcPos);
            srcPos = end;
            return JsonToken.NUMBER;
        }
        return accumulateNumber(first);
    }

    /**
     * Scans the literal whose first character, {@code first}, stands just before {@code srcPos}. Returns the index
     * that follows it, or {@link #INVALID_NUMBER}.
     */
    private int scanNumber(int first) {
        int q = exponentEnd(fractionEnd(integerEnd(first, srcPos)));
        // The grammar is complete: one more number character makes the whole run invalid ("01", "1.2.3").
        if (q >= 0 && q < srcLen && isNumberChar(src.charAt(q))) return INVALID_NUMBER;
        return q;
    }

    // Each phase takes the index it starts at and returns the one that follows it, or INVALID_NUMBER, which the
    // next phases hand on.

    private int integerEnd(int first, int q) {
        if (first == '0') return q;
        if (first != '-') return digitsEnd(q);
        if (q < srcLen && src.charAt(q) == '0') return q + 1;
        return requiredDigitsEnd(q);
    }

    private int fractionEnd(int q) {
        if (q < 0 || q >= srcLen || src.charAt(q) != '.') return q;
        return requiredDigitsEnd(q + 1);
    }

    private int exponentEnd(int q) {
        if (q < 0 || q >= srcLen || (src.charAt(q) != 'e' && src.charAt(q) != 'E')) return q;
        int digits = q + 1;
        if (digits < srcLen && (src.charAt(digits) == '+' || src.charAt(digits) == '-')) digits++;
        return requiredDigitsEnd(digits);
    }

    private int requiredDigitsEnd(int q) {
        return q < srcLen && isDigit(src.charAt(q)) ? digitsEnd(q + 1) : INVALID_NUMBER;
    }

    private int digitsEnd(int from) {
        String s = src;
        int end = srcLen;
        int q = from;
        while (q < end && isDigit(s.charAt(q))) q++;
        return q;
    }

    /** The error of an invalid literal starting at {@code start}, quoting its run of number characters. */
    private JsonParsingException invalidNumber(int start) {
        int end = start + 1;
        while (end < srcLen && isNumberChar(src.charAt(end))) end++;
        checkNumberLength(end - start); // the message quotes the run
        return error("Invalid JSON number: " + src.substring(start, end));
    }

}
