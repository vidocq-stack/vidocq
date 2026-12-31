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

import io.vidocq.jakartaee.foy.internal.error.ControlCharacters;

import java.util.Locale;

/**
 * The origin check of the FORM login action (BUG-20261219-52): a login posted from a page of another site would log
 * the visitor's browser into the account that page chose (login CSRF). A post to {@code j_security_check} is refused
 * when its {@code Sec-Fetch-Site} is {@code cross-site}, or when it carries an {@code Origin} that is neither
 * {@code null} nor the server's own (the scheme, host and port of the request). {@code same-origin},
 * {@code same-site} and {@code none} pass, and so does a post that sends neither header (an older client, a tool).
 */
public final class LoginOrigin {

    /**
     * The context init parameter that turns the check off: {@code false}, ignoring case and surrounding blanks.
     * Absent, blank or {@code true}: on. Another value stops the deployment.
     */
    public static final String CHECK_PARAMETER = "io.vidocq.foy.security.form-login-origin-check";

    /** The most characters of a request value quoted in a log line or a message. */
    private static final int QUOTED_LENGTH = 64;
    private static final String SCHEME_SEPARATOR = "://";

    private LoginOrigin() {
    }

    /**
     * Whether the check is on for {@code value}, the {@value #CHECK_PARAMETER} parameter ({@code null}: not set).
     *
     * @throws IllegalArgumentException when {@code value} is neither blank, {@code true} nor {@code false}
     */
    public static boolean checkEnabled(String value) {
        if (value == null || value.isBlank()) return true;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("the context parameter " + CHECK_PARAMETER
                    + " must be true or false, got " + quoted(value));
        };
    }

    /**
     * Whether a login post with {@code fetchSite} ({@code Sec-Fetch-Site}) and {@code origin} ({@code Origin}),
     * either {@code null} when absent, is refused by a server reached at {@code scheme}, {@code host} and
     * {@code port}.
     */
    static boolean refuses(String fetchSite, String origin, String scheme, String host, int port) {
        if (fetchSite != null && "cross-site".equalsIgnoreCase(fetchSite.trim())) return true;
        if (origin == null) return false;
        String trimmed = origin.trim();
        if ("null".equals(trimmed)) return false;
        Origin parsed = Origin.parse(trimmed);
        return parsed == null || !parsed.scheme().equalsIgnoreCase(scheme) || !parsed.isAt(host, port);
    }

    /**
     * Whether {@code origin} names the server's host and port on another scheme than the request's: what a proxy that
     * ends TLS and forwards over plain HTTP, without telling Foy, makes of every browser login. A port the origin
     * leaves out and a request on the default port of its own scheme count as the same port.
     */
    static boolean onlySchemeDiffers(String origin, String scheme, String host, int port) {
        Origin parsed = origin == null ? null : Origin.parse(origin.trim());
        if (parsed == null || parsed.scheme().equalsIgnoreCase(scheme) || !parsed.host().equalsIgnoreCase(host)) {
            return false;
        }
        return parsed.port() == port
                || (parsed.port() == defaultPort(parsed.scheme()) && port == defaultPort(scheme));
    }

    /** A serialised origin {@code scheme://host[:port]}; a missing port is the default one of the scheme. */
    private record Origin(String scheme, String host, int port) {

        /** {@code text} as an origin, or {@code null} when it is none. */
        static Origin parse(String text) {
            int separator = text.indexOf(SCHEME_SEPARATOR);
            if (separator <= 0) return null;
            String scheme = text.substring(0, separator);
            String authority = text.substring(separator + SCHEME_SEPARATOR.length());
            // An IPv6 literal keeps its brackets, as getServerName() answers it.
            int hostEnd = authority.startsWith("[") ? authority.indexOf(']') + 1 : authority.lastIndexOf(':');
            if (hostEnd == 0) return null;
            if (hostEnd < 0) hostEnd = authority.length();
            String host = authority.substring(0, hostEnd);
            String rest = authority.substring(hostEnd);
            if (!isPlainHost(host) || (!rest.isEmpty() && rest.charAt(0) != ':')) return null;
            int port = rest.isEmpty() ? defaultPort(scheme) : parsePort(rest.substring(1));
            return port < 0 ? null : new Origin(scheme, host, port);
        }

        boolean isAt(String serverHost, int serverPort) {
            return port == serverPort && host.equalsIgnoreCase(serverHost);
        }
    }

    /** No path, userinfo, query or fragment: an origin's host is never followed by any of them. */
    private static boolean isPlainHost(String host) {
        if (host.isEmpty()) return false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '/' || c == '@' || c == '?' || c == '#' || c <= 0x20) return false;
        }
        return true;
    }

    private static int defaultPort(String scheme) {
        return switch (scheme.toLowerCase(Locale.ROOT)) {
            case "http" -> 80;
            case "https" -> 443;
            default -> -1;
        };
    }

    /** The TCP port {@code digits} names, or {@code -1}. */
    private static int parsePort(String digits) {
        if (digits.isEmpty() || digits.length() > 5) return -1;
        int value = 0;
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') return -1;
            value = value * 10 + (c - '0');
        }
        return value >= 1 && value <= 65_535 ? value : -1;
    }

    /**
     * {@code value} quoted for a log line or a message: at most {@value #QUOTED_LENGTH} characters, then
     * {@code ...}, its control characters escaped; {@code none} when {@code null}.
     */
    static String quoted(String value) {
        if (value == null) return "none";
        boolean cut = value.length() > QUOTED_LENGTH;
        return "'" + ControlCharacters.escape(cut ? value.substring(0, QUOTED_LENGTH) : value)
                + (cut ? "..." : "") + "'";
    }
}
