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
package io.vidocq.transport.chappe.http.internal;

import io.vidocq.transport.chappe.api.internal.HeaderFields;

/**
 * The field syntax an HTTP/2 header block must hold to (RFC 9113 §8.2.1), for the server's HTTP/2 connection, which
 * reads requests, and the gRPC client, which reads responses: one rule on both sides (BUG-20261209-118,
 * BUG-20261216-12). Not an API.
 */
public final class Http2Fields {

    private Http2Fields() {}

    /**
     * Whether a field of a header or trailer section is well-formed: its name a pseudo-header's, or a token of no
     * uppercase letter (RFC 9110 §5.1); its value field-vchar, obs-text, SP and HTAB, so no NUL, CR, LF or other
     * control (RFC 9110 §5.5), neither starting nor ending with SP or HTAB. An empty name is not a token. HTTP/1.1
     * refuses the same bytes (BUG-20261205-104). A field that is not well-formed makes its message malformed.
     */
    public static boolean isWellFormed(String name, String value) {
        boolean nameOk = name.startsWith(":") || (HttpTokens.isToken(name) && noUppercase(name));
        return nameOk && HeaderFields.isFieldValue(value) && !startsOrEndsWithWhitespace(value);
    }

    private static boolean noUppercase(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z') return false;
        }
        return true;
    }

    private static boolean startsOrEndsWithWhitespace(String value) {
        if (value.isEmpty()) return false;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        return first == ' ' || first == '\t' || last == ' ' || last == '\t';
    }
}
