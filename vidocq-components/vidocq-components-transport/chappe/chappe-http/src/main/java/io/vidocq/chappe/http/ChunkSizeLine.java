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
package io.vidocq.chappe.http;

import java.io.IOException;

import io.vidocq.chappe.http.RequestBodyInputStream.MalformedBodyException;

/**
 * One chunk-size line of a chunked body, its CRLF excluded, checked one byte at a time against RFC 9112 §7.1:
 *
 * <pre>
 * chunk-size     = 1*HEXDIG
 * chunk-ext      = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )
 * chunk-ext-name = token
 * chunk-ext-val  = token / quoted-string
 * </pre>
 *
 * Any other byte fails the line; the reader ends the line at CRLF and never hands this class a CR or a LF. So a line
 * Chappe accepts gives no room to read it another way: a front proxy that sees a line end, a quoted string or the
 * last chunk elsewhere fails it, or agrees with Chappe on where the chunk starts and ends (BUG-20261205-85).
 */
final class ChunkSizeLine {

    private enum Part {
        /** In the chunk size. */
        SIZE,
        /** Whitespace after the size or after a value: more of it, or {@code ;}. */
        BWS_BEFORE_SEMICOLON,
        /** After {@code ;}: whitespace, or the first byte of an extension name. */
        BEFORE_NAME,
        /** In an extension name. */
        NAME,
        /** Whitespace after a name: more of it, {@code =} or {@code ;}. */
        AFTER_NAME,
        /** After {@code =}: whitespace, a token or a quoted string. */
        BEFORE_VALUE,
        /** In a value that is a token. */
        TOKEN_VALUE,
        /** In a quoted string. */
        QUOTED_VALUE,
        /** After a backslash in a quoted string. */
        QUOTED_PAIR,
        /** Right after the closing quote of a quoted string. */
        AFTER_QUOTED_VALUE
    }

    private Part part = Part.SIZE;
    private long size;
    private boolean sizeDigits;

    /** Takes the next byte of the line, neither CR nor LF. */
    void accept(int b) throws IOException {
        part = switch (part) {
            case SIZE -> inSize(b);
            case BWS_BEFORE_SEMICOLON, AFTER_QUOTED_VALUE -> isBws(b) ? Part.BWS_BEFORE_SEMICOLON : semicolon(b);
            case BEFORE_NAME -> isBws(b) ? Part.BEFORE_NAME : nameStart(b);
            case NAME -> inName(b);
            case AFTER_NAME -> isBws(b) ? Part.AFTER_NAME : afterName(b);
            case BEFORE_VALUE -> beforeValue(b);
            case TOKEN_VALUE -> inTokenValue(b);
            case QUOTED_VALUE -> inQuotedValue(b);
            case QUOTED_PAIR -> quotedPair(b);
        };
    }

    /** The chunk size, once the line ended at its CRLF; fails when the line stopped short of a whole one. */
    long size() throws IOException {
        return switch (part) {
            case SIZE -> {
                if (!sizeDigits) throw emptySize();
                yield size;
            }
            case NAME, TOKEN_VALUE, AFTER_QUOTED_VALUE -> size;
            default -> throw invalidExtension();
        };
    }

    private Part inSize(int b) throws IOException {
        int digit = hexDigit(b);
        if (digit >= 0) {
            if (size > (Long.MAX_VALUE >> 4)) throw new MalformedBodyException("Chunk size overflow");
            size = (size << 4) | digit;
            sizeDigits = true;
            return Part.SIZE;
        }
        if (b != ';' && !isBws(b)) throw new MalformedBodyException("Invalid hex digit in chunk size: " + (char) b);
        // ';' or whitespace before any digit: no chunk size, never the last chunk
        if (!sizeDigits) throw emptySize();
        return b == ';' ? Part.BEFORE_NAME : Part.BWS_BEFORE_SEMICOLON;
    }

    private static Part semicolon(int b) throws IOException {
        if (b != ';') throw invalidExtension();
        return Part.BEFORE_NAME;
    }

    private static Part nameStart(int b) throws IOException {
        if (!isTchar(b)) throw invalidExtension();
        return Part.NAME;
    }

    private static Part inName(int b) throws IOException {
        if (isTchar(b)) return Part.NAME;
        return isBws(b) ? Part.AFTER_NAME : afterName(b);
    }

    private static Part afterName(int b) throws IOException {
        if (b == '=') return Part.BEFORE_VALUE;
        return semicolon(b);
    }

    private static Part beforeValue(int b) throws IOException {
        if (isBws(b)) return Part.BEFORE_VALUE;
        if (b == '"') return Part.QUOTED_VALUE;
        if (!isTchar(b)) throw invalidExtension();
        return Part.TOKEN_VALUE;
    }

    private static Part inTokenValue(int b) throws IOException {
        if (isTchar(b)) return Part.TOKEN_VALUE;
        return isBws(b) ? Part.BWS_BEFORE_SEMICOLON : semicolon(b);
    }

    /** RFC 9110 §5.6.4: {@code qdtext = HTAB / SP / %x21 / %x23-5B / %x5D-7E / obs-text}. */
    private static Part inQuotedValue(int b) throws IOException {
        if (b == '"') return Part.AFTER_QUOTED_VALUE;
        if (b == '\\') return Part.QUOTED_PAIR;
        if (!isBws(b) && !isVisibleOrObsText(b)) throw invalidExtension();
        return Part.QUOTED_VALUE;
    }

    /** RFC 9110 §5.6.4: {@code quoted-pair = "\" ( HTAB / SP / VCHAR / obs-text )}. */
    private static Part quotedPair(int b) throws IOException {
        if (!isBws(b) && !isVisibleOrObsText(b)) throw invalidExtension();
        return Part.QUOTED_VALUE;
    }

    /** SP or HTAB: {@code BWS} and {@code OWS} are made of them (RFC 9110 §5.6.3). */
    static boolean isBws(int b) {
        return b == ' ' || b == '\t';
    }

    /** VCHAR or obs-text: with SP and HTAB, the bytes of a field value (RFC 9110 §5.5). */
    static boolean isVisibleOrObsText(int b) {
        return (b >= 0x21 && b <= 0x7E) || b >= 0x80;
    }

    /** RFC 9110 §5.6.2 {@code tchar}. */
    static boolean isTchar(int b) {
        return (b >= 'a' && b <= 'z')
                || (b >= 'A' && b <= 'Z')
                || (b >= '0' && b <= '9')
                || (b < 0x80 && "!#$%&'*+-.^_`|~".indexOf(b) >= 0);
    }

    private static int hexDigit(int b) {
        if (b >= '0' && b <= '9') return b - '0';
        if (b >= 'a' && b <= 'f') return b - 'a' + 10;
        if (b >= 'A' && b <= 'F') return b - 'A' + 10;
        return -1;
    }

    private static IOException emptySize() {
        return new MalformedBodyException("Empty chunk size");
    }

    private static IOException invalidExtension() {
        return new MalformedBodyException("Invalid chunk extension");
    }
}
