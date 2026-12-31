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

import jakarta.json.JsonException;
import jakarta.json.JsonString;

/**
 * The JSON Pointer of a value, as the diff of two documents builds it (BUG-20261219-36): the pointer of its parent and
 * one more token, linked, not a text that copies the whole pointer of its parent. The diff gave each child the text of
 * its parent's pointer and one more token, and kept one copy per operation it emitted: a key of a million characters
 * over an array of a hundred thousand values made a hundred thousand copies of the key, and a hundred gigabytes. A
 * pointer is now written when something reads it ({@link #getString()}), and the children of a value share its link.
 *
 * <p>It is the {@code path} of an operation of the patch the diff returns, a {@link JsonString} like any other: it
 * equals any string of the same text, and has its hash code. It keeps no copy of its text: each reading writes it.</p>
 */
final class PointerPath implements JsonString {

    /** The characters copied to build the tokens and to write the text of pointers, for a test. */
    static final class Copied {
        private long chars;

        void add(long count) {
            chars += count;
        }

        long chars() {
            return chars;
        }
    }

    /** The longest text a {@link String} holds, with room for the header of the array that backs it. */
    private static final long MAX_TEXT = Integer.MAX_VALUE - 8L;

    /** The pointer of the parent, {@code null} for the root. */
    private final PointerPath parent;
    /** The token, escaped as RFC 6901 wants; empty for the root. */
    private final String token;
    /** The length of the text of the pointer. */
    private final long length;
    private final Copied copied;

    private PointerPath(PointerPath parent, String token, Copied copied) {
        this.parent = parent;
        this.token = token;
        this.copied = copied;
        this.length = parent == null ? 0 : parent.length + 1L + token.length();
    }

    /** The pointer of the whole document: the empty text. */
    static PointerPath root(Copied copied) {
        return new PointerPath(null, "", copied);
    }

    /** The pointer of the child of this value named by {@code escapedToken}, which is escaped already. */
    PointerPath child(String escapedToken) {
        copied.add(escapedToken.length());
        return new PointerPath(this, escapedToken, copied);
    }

    @Override public ValueType getValueType() {
        return ValueType.STRING;
    }

    /** The text of the pointer, written from the tokens of the links, from the last to the first. */
    @Override public String getString() {
        if (length > MAX_TEXT) throw new JsonException("JSON Pointer too long: " + length + " characters");
        char[] text = new char[(int) length];
        int end = text.length;
        for (PointerPath node = this; node.parent != null; node = node.parent) {
            int start = end - node.token.length();
            node.token.getChars(0, node.token.length(), text, start);
            text[--start] = '/';
            end = start;
        }
        copied.add(length);
        return new String(text);
    }

    @Override public CharSequence getChars() {
        return getString();
    }

    /** {@link JsonString#equals}: any string of the same text. */
    @Override public boolean equals(Object o) {
        return o == this || (o instanceof JsonString other && getString().equals(other.getString()));
    }

    @Override public int hashCode() {
        return getString().hashCode();
    }

    @Override public String toString() {
        return JsonStringEscaper.quote(getString());
    }
}
