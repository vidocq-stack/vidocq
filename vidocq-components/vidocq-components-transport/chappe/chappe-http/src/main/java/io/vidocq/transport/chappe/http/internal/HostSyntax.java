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

/**
 * The syntax of a {@code Host} field value and of an HTTP/2 {@code :authority}, {@code uri-host [":" port]} (RFC 9110
 * §7.2, RFC 9113 §8.3.1, RFC 3986 §3.2.2 and §3.2.3), and of a {@code :scheme} (RFC 3986 §3.1). The server builds
 * {@code Request.uri()} from the host: a {@code /}, {@code ?}, {@code #} or {@code @} in it would end the authority
 * early and move the path of the URI away from the one the router matched (BUG-20261205-86). Not an API: the
 * connections of this module share it.
 *
 * <p>A host is a registered name (unreserved characters and percent-encodings), an IPv4 address (a registered name
 * too), or an IPv6 literal in brackets. An {@code IPvFuture} literal, which {@code java.net.URI} cannot parse, and an
 * IPv6 zone are refused. The port, when there is one, holds at most five digits and is at most 65535; {@code host:}
 * with no digit is allowed, as RFC 3986 allows it. The whole value may be empty, as RFC 9110 §7.2 asks of a request
 * whose target URI has no authority; a host is never empty before a port ({@code :80}).
 *
 * <p>The registered name is narrower than RFC 3986's, which also allows the sub-delims {@code !$&'()*+,;=}: none of
 * them appears in a host name DNS resolves, and a {@code ,} or {@code ;} in a {@code Host} splits it in a consumer that
 * reads it as a list, a cache key or a log line, as most servers refuse them (BUG-20261210-35).
 */
public final class HostSyntax {

    private static final int MAX_PORT = 65_535;
    private static final int MAX_PORT_DIGITS = 5;
    private static final int IPV6_GROUPS = 8;

    private HostSyntax() {}

    /** Whether {@code value} is {@code uri-host [":" port]}; {@code false} for {@code null}. */
    public static boolean isHost(String value) {
        if (value == null) return false;
        if (value.isEmpty()) return true;
        int end = value.startsWith("[") ? ipLiteralEnd(value) : regNameEnd(value); // just after the host
        if (end <= 0) return false; // no host, or an empty one before a port
        return end == value.length() || (value.charAt(end) == ':' && isPort(value, end + 1, value.length()));
    }

    /** The index just after the IPv6 literal in brackets that starts {@code value}; -1 when it is none. */
    private static int ipLiteralEnd(String value) {
        int close = value.indexOf(']');
        return close >= 0 && isIpv6(value, 1, close) ? close + 1 : -1;
    }

    /**
     * The index of the first {@code :} of {@code value}, or its length, when what comes before is a registered name
     * (maybe empty); -1 when it is not.
     */
    private static int regNameEnd(String value) {
        int i = 0;
        while (i < value.length() && value.charAt(i) != ':') {
            i = regNameCharEnd(value, i);
            if (i < 0) return -1;
        }
        return i;
    }

    /**
     * The index just after the character of a registered name at {@code i}: an unreserved character, or a
     * percent-encoding of three characters; -1 when there is none.
     */
    private static int regNameCharEnd(String value, int i) {
        char c = value.charAt(i);
        if (c != '%') return isUnreserved(c) ? i + 1 : -1;
        boolean encoded = i + 2 < value.length() && isHexDigit(value.charAt(i + 1)) && isHexDigit(value.charAt(i + 2));
        return encoded ? i + 3 : -1;
    }

    /** Whether {@code value} is {@code ALPHA *( ALPHA / DIGIT / "+" / "-" / "." )}; {@code false} for {@code null}. */
    public static boolean isScheme(String value) {
        if (value == null || value.isEmpty() || !isAlpha(value.charAt(0))) return false;
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!isAlpha(c) && !isDigit(c) && c != '+' && c != '-' && c != '.') return false;
        }
        return true;
    }

    /** An empty port, or at most five digits worth at most 65535. */
    private static boolean isPort(String s, int from, int to) {
        if (to - from > MAX_PORT_DIGITS) return false;
        int port = 0;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (!isDigit(c)) return false;
            port = port * 10 + (c - '0');
        }
        return port <= MAX_PORT;
    }

    /**
     * Whether {@code s[from, to)} is an RFC 3986 {@code IPv6address}: eight groups of one to four hexadecimal digits,
     * the last two maybe written as an IPv4 address, one run of groups maybe compressed to {@code ::}.
     */
    private static boolean isIpv6(String s, int from, int to) {
        int compression = s.indexOf("::", from);
        if (compression < 0 || compression > to - 2) {
            return groups(s, from, to, true) == IPV6_GROUPS;
        }
        // A second "::", or a third colon, leaves an empty group on one side: groups() refuses it.
        int head = compression == from ? 0 : groups(s, from, compression, false);
        int tail = compression + 2 == to ? 0 : groups(s, compression + 2, to, true);
        return head >= 0 && tail >= 0 && head + tail < IPV6_GROUPS;
    }

    /**
     * How many groups {@code s[from, to)} holds, {@code h16 *( ":" h16 )}, an IPv4 address counting for two when
     * {@code ipv4Last} lets it end the run; -1 when it is not such a run.
     */
    private static int groups(String s, int from, int to, boolean ipv4Last) {
        int count = 0;
        int start = from;
        while (start <= to) {
            int end = s.indexOf(':', start);
            if (end < 0 || end > to) end = to;
            int dot = s.indexOf('.', start);
            if (end == to && ipv4Last && dot >= 0 && dot < to) {
                return isIpv4(s, start, to) ? count + 2 : -1;
            }
            if (!isGroup(s, start, end)) return -1;
            count++;
            start = end + 1;
        }
        return count;
    }

    /** One to four hexadecimal digits. */
    private static boolean isGroup(String s, int from, int to) {
        if (to - from < 1 || to - from > 4) return false;
        for (int i = from; i < to; i++) {
            if (!isHexDigit(s.charAt(i))) return false;
        }
        return true;
    }

    /** Four {@code dec-octet}s, 0 to 255 without a leading zero, separated by dots. */
    private static boolean isIpv4(String s, int from, int to) {
        int i = from;
        for (int octet = 0; octet < 4; octet++) {
            if (octet > 0) {
                if (i >= to || s.charAt(i) != '.') return false;
                i++;
            }
            int start = i;
            int value = 0;
            while (i < to && i - start < 3 && isDigit(s.charAt(i))) {
                value = value * 10 + (s.charAt(i) - '0');
                i++;
            }
            int digits = i - start;
            if (digits == 0 || value > 255 || (digits > 1 && s.charAt(start) == '0')) return false;
        }
        return i == to;
    }

    private static boolean isUnreserved(char c) {
        return isAlpha(c) || isDigit(c) || c == '-' || c == '.' || c == '_' || c == '~';
    }

    private static boolean isAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHexDigit(char c) {
        return isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }
}
