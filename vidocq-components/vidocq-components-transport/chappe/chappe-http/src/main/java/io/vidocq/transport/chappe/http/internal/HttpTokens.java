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

import io.vidocq.transport.chappe.api.HttpMethod;

/**
 * Tokens of the request head (RFC 9110 §5.6.2) and the method one names (RFC 9110 §9.1), for the HTTP/1.1 parser, the
 * chunked decoder and the HTTP/2 connection alike. A method is case-sensitive: {@code head} is not {@code HEAD}, and a
 * server that served it as {@code HEAD} sent a response without the body a front proxy waits for (BUG-20261205-104).
 * Not an API: the connections of this module share it.
 */
public final class HttpTokens {

    private static final HttpMethod[] METHODS = HttpMethod.values();

    private HttpTokens() {}

    /** RFC 9110 §5.6.2 {@code tchar}. */
    public static boolean isTchar(int b) {
        return (b >= 'a' && b <= 'z')
                || (b >= 'A' && b <= 'Z')
                || (b >= '0' && b <= '9')
                || (b < 0x80 && "!#$%&'*+-.^_`|~".indexOf(b) >= 0);
    }

    /** Whether {@code s} is a token: one {@code tchar} at least, and nothing else. */
    public static boolean isToken(CharSequence s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!isTchar(s.charAt(i))) return false;
        }
        return true;
    }

    /**
     * The method spelled exactly {@code s}, case included; {@code null} when Chappe implements none by that name, or
     * {@code s} is {@code null}. {@link HttpMethod#of(String)} ignores the case, so the wire never reaches it.
     */
    public static HttpMethod method(CharSequence s) {
        if (s == null) return null;
        for (HttpMethod method : METHODS) {
            if (method.name().contentEquals(s)) return method;
        }
        return null;
    }
}
