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

import io.vidocq.transport.chappe.api.Headers;

/**
 * The {@code Content-Length} a response of the application declares, read the same way over HTTP/1.1 and HTTP/2: the
 * body length wins over a value that is not its own (BUG-20261211-19, BUG-20261211-55), and a value next to a body of
 * unknown length bounds it (BUG-20261211-62). Not an API: exported to {@code io.vidocq.transport.chappe.core} alone.
 */
public final class ContentLengths {

    /** The field name, as the application may spell it: compared without regard to case. */
    public static final String NAME = "Content-Length";

    /** The most digits a length may have: 18 always fit a {@code long}. */
    private static final int MAX_DIGITS = 18;

    private ContentLengths() {}

    /**
     * The length every {@code Content-Length} of {@code headers} names, {@code -1} when none is set, or when one is not a
     * single decimal number of at most 18 digits, or two disagree.
     */
    public static long declared(Headers headers) {
        long declared = -1;
        for (String value : headers.all(NAME)) {
            long length = decimal(value.strip());
            if (length < 0 || (declared >= 0 && length != declared)) return -1;
            declared = length;
        }
        return declared;
    }

    /** Whether every {@code Content-Length} of {@code headers} is {@code length}, written as Chappe would write it. */
    public static boolean declares(Headers headers, long length) {
        String expected = Long.toString(length);
        for (String value : headers.all(NAME)) {
            if (!expected.equals(value.strip())) return false;
        }
        return true;
    }

    /** {@code value} as a decimal number of 1 to 18 ASCII digits, {@code -1} otherwise. */
    private static long decimal(String value) {
        if (value.isEmpty() || value.length() > MAX_DIGITS) return -1;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        return Long.parseLong(value);
    }
}
