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

/**
 * The dot segments of a raw request path (RFC 3986 §3.3): a segment {@code .} or {@code ..}, also when its dots are
 * percent-encoded ({@code %2e}, §6.2.2.2), when it carries parameters ({@code ..;x}), or when it is cut off by an
 * encoded separator ({@code %2F}, {@code %5C}) or a backslash, which some proxies decode or treat as one. A servlet
 * container, a reverse proxy or a gateway in front of Cassini resolves them (§5.2.4, Servlet 6.0 §3.5.2) before it
 * maps the request and decides on its security constraints, while a template variable of Cassini matches them as
 * they are: the two would see two different resources (vidocq-security-scans#124, scan finding {@code 20261203-F17}).
 * One pass over the path, whatever its length.
 */
final class DotSegments {

    private static final String ENCODED_DOT = "%2e";
    private static final String ENCODED_SLASH = "%2f";
    private static final String ENCODED_BACKSLASH = "%5c";
    private static final int ESCAPE = 3;

    private DotSegments() {
    }

    /** True when a segment of {@code rawPath} is a dot segment, in any of the forms above. */
    static boolean in(String rawPath) {
        int dots = 0;
        boolean other = false;
        boolean parameters = false;
        int i = 0;
        int length = rawPath.length();
        while (i <= length) {
            int separator = i == length ? 1 : separator(rawPath, i);
            if (separator > 0) {
                if (!other && (dots == 1 || dots == 2)) return true;
                dots = 0;
                other = false;
                parameters = false;
                i += separator;
            } else if (parameters) {
                i++;
            } else if (rawPath.charAt(i) == ';') {
                parameters = true;
                i++;
            } else if (rawPath.charAt(i) == '.') {
                dots++;
                i++;
            } else if (escape(rawPath, i, ENCODED_DOT)) {
                dots++;
                i += ESCAPE;
            } else {
                other = true;
                i++;
            }
        }
        return false;
    }

    /** The length of the separator at {@code i}: {@code /}, a backslash, or one encoded; 0 for none. */
    private static int separator(String path, int i) {
        char c = path.charAt(i);
        if (c == '/' || c == '\\') return 1;
        return escape(path, i, ENCODED_SLASH) || escape(path, i, ENCODED_BACKSLASH) ? ESCAPE : 0;
    }

    private static boolean escape(String path, int i, String escape) {
        return path.regionMatches(true, i, escape, 0, ESCAPE);
    }
}
