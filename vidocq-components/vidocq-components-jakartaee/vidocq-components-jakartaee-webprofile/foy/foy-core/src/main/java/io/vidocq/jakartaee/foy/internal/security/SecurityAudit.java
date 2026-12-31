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
package io.vidocq.jakartaee.foy.internal.security;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The security audit log of Foy (ADR 0002 of the runtime): one line per login, failed login, logout and request a
 * constraint refuses, on the {@link System.Logger} {@value #LOGGER_NAME}, INFO for a success and WARNING for a
 * failure or a denial. A line is {@code event=… outcome=… mechanism=… user=… remote=… uri=… reason=…}, in that
 * order, {@code -} for a field that has no value. A value the client wrote is quoted and escaped: no line break nor
 * control character reaches the log. A line never holds a password, a session id or a request body.
 */
public final class SecurityAudit {

    /** The name of the logger, shared by every Vidocq brick that writes security events. */
    public static final String LOGGER_NAME = "io.vidocq.security.audit";
    /** The longest value of a field, in characters; a longer one is cut and ends with {@code ...}. */
    static final int MAX_VALUE_LENGTH = 256;

    static final String INVALID_CREDENTIALS = "invalid-credentials";
    static final String MISSING_CREDENTIALS = "missing-credentials";
    static final String MALFORMED_CREDENTIALS = "malformed-credentials";
    static final String STORE_FAILURE = "store-failure";

    private static final System.Logger LOG = System.getLogger(LOGGER_NAME);

    private SecurityAudit() {}

    /** A login of {@code user} by {@code mechanism} ({@code getAuthType()}) succeeded, at INFO. */
    static void loginSucceeded(HttpServletRequest req, String mechanism, String user) {
        write(System.Logger.Level.INFO, "login", "success", req, mechanism, user, null);
    }

    /** A login failed, at WARNING; {@code user} is the name the client gave, or {@code null}. */
    static void loginFailed(HttpServletRequest req, String mechanism, String user, String reason) {
        write(System.Logger.Level.WARNING, "login", "failure", req, mechanism, user, reason);
    }

    /** {@code user} logged out, at INFO. */
    static void loggedOut(HttpServletRequest req, String mechanism, String user) {
        write(System.Logger.Level.INFO, "logout", "success", req, mechanism, user, null);
    }

    /** A constraint refused the request, at WARNING; the caller, when any, is the request's. */
    static void accessDenied(HttpServletRequest req, String reason) {
        write(System.Logger.Level.WARNING, "access", "denied", req, req.getAuthType(), req.getRemoteUser(), reason);
    }

    private static void write(System.Logger.Level level, String event, String outcome, HttpServletRequest req,
                              String mechanism, String user, String reason) {
        if (!LOG.isLoggable(level)) return;
        LOG.log(level, line(event, outcome, mechanism, user, req.getRemoteAddr(), req.getRequestURI(), reason));
    }

    /** The line of one event: every field, in order. */
    static String line(String event, String outcome, String mechanism, String user, String remote, String uri,
                       String reason) {
        return "event=" + event + " outcome=" + outcome + " mechanism=" + value(mechanism) + " user=" + value(user)
                + " remote=" + value(remote) + " uri=" + value(uri) + " reason=" + value(reason);
    }

    /**
     * {@code raw} as a field value: {@code -} for {@code null}; as is when it is printable ASCII without a space, a
     * quote, a backslash or an equals sign; quoted otherwise, with {@code "} and {@code \} escaped by a backslash and
     * every control, format or line separator character as {@code \}{@code uXXXX}. Cut at
     * {@value #MAX_VALUE_LENGTH} characters.
     */
    static String value(String raw) {
        if (raw == null) return "-";
        String v = raw.length() > MAX_VALUE_LENGTH ? raw.substring(0, MAX_VALUE_LENGTH) + "..." : raw;
        if (!v.isEmpty() && v.chars().allMatch(c -> c > ' ' && c < 0x7f && c != '"' && c != '\\' && c != '=')) {
            return v;
        }
        var out = new StringBuilder(v.length() + 8).append('"');
        v.chars().forEach(c -> {
            if (c == '"' || c == '\\') out.append('\\').append((char) c);
            else if (Character.isISOControl(c) || unsafe(Character.getType(c))) {
                out.append(String.format("\\u%04x", c));
            } else out.append((char) c);
        });
        return out.append('"').toString();
    }

    private static boolean unsafe(int type) {
        return type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.SURROGATE;
    }
}
