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
package io.vidocq.jakartaee.kerckhoffs.core.internal.mechanism;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The security audit log of the built-in mechanisms (ADR 0002 of the runtime): one line per login they check, on the
 * {@link System.Logger} {@value #LOGGER_NAME} every Vidocq brick shares, INFO for a success and WARNING for a
 * failure. A mechanism of Kerckhoffs answers in place of the container's, so the container never sees the
 * credential: it writes the login itself; the container still writes the logout and the denials. A line is
 * {@code event=login outcome=… mechanism=… user=… remote=… uri=… reason=…}; it never holds a password.
 */
final class SecurityAudit {

    /** The name of the logger, shared by every Vidocq brick that writes security events. */
    static final String LOGGER_NAME = "io.vidocq.security.audit";
    static final String INVALID_CREDENTIALS = "invalid-credentials";
    static final String MISSING_CREDENTIALS = "missing-credentials";
    /** The longest value of a field, in characters. */
    private static final int MAX = 256;

    private static final System.Logger LOG = System.getLogger(LOGGER_NAME);

    private SecurityAudit() {
    }

    /** {@code user} logged in by {@code mechanism}. */
    static void loginSucceeded(HttpServletRequest request, String mechanism, String user) {
        write(System.Logger.Level.INFO, "success", request, mechanism, user, null);
    }

    /** A login failed; {@code user} is the name the client gave, or {@code null}. */
    static void loginFailed(HttpServletRequest request, String mechanism, String user, String reason) {
        write(System.Logger.Level.WARNING, "failure", request, mechanism, user, reason);
    }

    private static void write(System.Logger.Level level, String outcome, HttpServletRequest request,
                              String mechanism, String user, String reason) {
        if (LOG.isLoggable(level)) {
            String[] fields = {"event", "login", "outcome", outcome, "mechanism", mechanism, "user", user,
                    "remote", request.getRemoteAddr(), "uri", request.getRequestURI(), "reason", reason};
            var line = new StringBuilder();
            for (int i = 0; i < fields.length; i += 2) {
                if (i > 0) line.append(' ');
                line.append(fields[i]).append('=').append(escaped(fields[i + 1]));
            }
            LOG.log(level, line.toString());
        }
    }

    /**
     * {@code -} for {@code null}; plain printable ASCII as is; anything else quoted, {@code "} and {@code \} after a
     * backslash, and a control, format or separator character as {@code \}{@code uXXXX}, so a value never breaks the
     * line. Cut at 256 characters.
     */
    static String escaped(String value) {
        if (value == null) return "-";
        String v = value.length() <= MAX ? value : value.substring(0, MAX) + "...";
        boolean bare = !v.isEmpty();
        var quoted = new StringBuilder("\"");
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            bare &= c > ' ' && c < 0x7f && c != '"' && c != '\\' && c != '=';
            switch (Character.getType(c)) {
                case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.LINE_SEPARATOR,
                     Character.PARAGRAPH_SEPARATOR -> quoted.append(String.format("\\u%04x", (int) c));
                default -> quoted.append(c == '"' || c == '\\' ? "\\" + c : String.valueOf(c));
            }
        }
        return bare ? v : quoted.append('"').toString();
    }
}
