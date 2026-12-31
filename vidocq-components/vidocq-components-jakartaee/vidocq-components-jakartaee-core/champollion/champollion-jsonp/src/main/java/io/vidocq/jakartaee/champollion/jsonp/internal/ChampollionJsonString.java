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

import jakarta.json.JsonString;

/**
 * Immutable {@link JsonString} implementation. Jakarta JSON-P §4.4.
 *
 * @param value decoded string (escapes already resolved, no surrounding quotes)
 */
public record ChampollionJsonString(String value) implements JsonString {

    public ChampollionJsonString {
        if (value == null) throw new NullPointerException("value is null");
    }

    @Override public ValueType getValueType() { return ValueType.STRING; }

    @Override public String getString() { return value; }

    @Override public CharSequence getChars() { return value; }

    /** {@link JsonString#equals}: any string of the same text, whoever implements it (a pointer the diff builds). */
    @Override public boolean equals(Object o) {
        return o == this || (o instanceof JsonString other && value.equals(other.getString()));
    }

    /** {@link JsonString#hashCode}: the hash code of the text. */
    @Override public int hashCode() { return value.hashCode(); }

    @Override public String toString() { return JsonStringEscaper.quote(value); }
}
