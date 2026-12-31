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
 * The forms of a request target (RFC 9112 §3.2) and of an HTTP/2 {@code :path} (RFC 9113 §8.3.1). The server builds
 * {@code Request.uri()} from the target: a target of no form ({@code javascript:/admin}), or with a fragment
 * ({@code /admin#/public}), gave a URI whose path was not the one the router matched (BUG-20261205-86). Not an API:
 * the connections of this module share it.
 *
 * <p>The characters of a path are not checked here beyond {@code #}, a space and the control bytes: a target that
 * {@code java.net.URI} refuses ({@code /a|b}) is still served, and only {@code uri()} fails on it. A space or a control
 * byte, HTAB and DEL included, is refused: a front proxy may end the target at it, or strip it, and route another path
 * than the server (BUG-20261205-104). Bytes above {@code 0x7F} pass, as some clients send UTF-8 unencoded.
 */
public final class RequestTargets {

    private static final String HTTP = "http://";
    private static final String HTTPS = "https://";

    private RequestTargets() {}

    /**
     * Whether {@code target} is a request target of HTTP/1.x for {@code method}: an origin-form ({@code /...}), an
     * {@code http} or {@code https} absolute-form whose authority is {@code host[:port]} (no userinfo), {@code *} for
     * {@code OPTIONS}, or {@code host:port} for {@code CONNECT}, the only form a {@code CONNECT} takes. None holds a
     * {@code #}, a space or a control byte.
     */
    public static boolean isHttp1Target(String target, HttpMethod method) {
        if (!holdsTargetBytesOnly(target)) return false;
        if (method == HttpMethod.CONNECT) return isAuthorityForm(target);
        if (target.charAt(0) == '/') return true;
        if ("*".equals(target)) return method == HttpMethod.OPTIONS;
        return absoluteFormAuthorityEnd(target) >= 0;
    }

    /**
     * The authority of {@code target} when it is an absolute-form of HTTP/1.x ({@code host[:port]}, see
     * {@link #isHttp1Target}); {@code null} for any other target. It names the host of the request (RFC 9112 §3.2.2):
     * see {@link #hostNamesTargetAuthority}.
     */
    public static String absoluteFormAuthority(String target) {
        int end = absoluteFormAuthorityEnd(target);
        return end < 0 ? null : target.substring(authorityStart(target), end);
    }

    /**
     * The path and query of {@code target} when it is an absolute-form of HTTP/1.x, with {@code /} as its path when it
     * has none ({@code http://h?q} gives {@code /?q}); {@code null} for any other target. The router matches this path
     * as it matches an origin-form (RFC 9112 §3.2.2, BUG-20261209-119).
     */
    public static String absoluteFormPathAndQuery(String target) {
        int end = absoluteFormAuthorityEnd(target);
        if (end < 0) return null;
        if (end == target.length()) return "/";
        return target.charAt(end) == '/' ? target.substring(end) : "/" + target.substring(end);
    }

    /**
     * Whether the {@code Host} field value {@code host} names the authority of the absolute-form {@code target}: the
     * same host, ignoring case, and the same port, an absent or empty port being the default port of the target's
     * scheme (80 for {@code http}, 443 for {@code https}). Both must already be {@code host[:port]}. RFC 9112 §3.2.2
     * lets a server ignore a {@code Host} that differs; Chappe refuses it instead, as Tomcat does by default, so that a
     * front proxy that routes on {@code Host} and the server never name two hosts for one request
     * (BUG-20261209-119).
     */
    public static boolean hostNamesTargetAuthority(String host, String target) {
        String authority = absoluteFormAuthority(target);
        if (host == null || authority == null) return false;
        int defaultPort = target.regionMatches(true, 0, HTTPS, 0, HTTPS.length()) ? 443 : 80;
        return hostOf(host).equalsIgnoreCase(hostOf(authority))
                && portOf(host, defaultPort) == portOf(authority, defaultPort);
    }

    /**
     * Where the authority of {@code target} ends when it is an {@code http(s)} absolute-form whose authority is
     * {@code host[:port]} with a host that is not empty ({@code http://:80/} names none), and that holds no byte a
     * target may not hold; -1 otherwise.
     */
    private static int absoluteFormAuthorityEnd(String target) {
        // The prefix first: an origin-form, what nearly every request carries, is not scanned.
        int authority = target == null ? -1 : authorityStart(target);
        if (authority < 0 || !holdsTargetBytesOnly(target)) return -1;
        int end = authorityEnd(target, authority);
        if (end == authority) return -1;
        String hostAndPort = target.substring(authority, end);
        return (HostSyntax.isHost(hostAndPort) && !hostOf(hostAndPort).isEmpty()) ? end : -1;
    }

    /** The host of a {@code host[:port]}, an IPv6 literal with its brackets. */
    private static String hostOf(String hostAndPort) {
        int colon = portSeparator(hostAndPort);
        return colon < 0 ? hostAndPort : hostAndPort.substring(0, colon);
    }

    /** The port of a valid {@code host[:port]}; {@code defaultPort} when it has none or an empty one. */
    private static int portOf(String hostAndPort, int defaultPort) {
        int colon = portSeparator(hostAndPort);
        if (colon < 0 || colon == hostAndPort.length() - 1) return defaultPort;
        return Integer.parseInt(hostAndPort, colon + 1, hostAndPort.length(), 10);
    }

    /** The index of the {@code :} before the port of a {@code host[:port]}, after an IPv6 literal; -1 without one. */
    private static int portSeparator(String hostAndPort) {
        int bracket = hostAndPort.startsWith("[") ? hostAndPort.indexOf(']') : -1;
        return hostAndPort.indexOf(':', bracket + 1);
    }

    /**
     * Whether {@code path} is an HTTP/2 {@code :path} for {@code method}: an origin-form, or {@code *} for
     * {@code OPTIONS}; without {@code #}, a space or a control byte.
     */
    public static boolean isHttp2Path(String path, HttpMethod method) {
        if (!holdsTargetBytesOnly(path)) return false;
        return path.charAt(0) == '/' || ("*".equals(path) && method == HttpMethod.OPTIONS);
    }

    /** Whether {@code target} is not empty and holds no {@code #}, no space and no control byte (DEL included). */
    private static boolean holdsTargetBytesOnly(String target) {
        if (target == null || target.isEmpty()) return false;
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c <= ' ' || c == 0x7F || c == '#') return false;
        }
        return true;
    }

    /** Whether {@code target} starts as an {@code http} or {@code https} absolute-form, whatever its case. */
    public static boolean isAbsoluteForm(String target) {
        return authorityStart(target) >= 0;
    }

    /**
     * Whether {@code target} is {@code uri-host ":" port}, the authority-form of a {@code CONNECT}: a host and a port
     * of at least one digit.
     */
    public static boolean isAuthorityForm(String target) {
        if (target == null || !HostSyntax.isHost(target)) return false;
        int colon = portSeparator(target);
        return colon > 0 && colon < target.length() - 1;
    }

    /** The index of the authority of an {@code http(s)://} target; -1 when it is none. */
    private static int authorityStart(String target) {
        if (target.regionMatches(true, 0, HTTP, 0, HTTP.length())) return HTTP.length();
        if (target.regionMatches(true, 0, HTTPS, 0, HTTPS.length())) return HTTPS.length();
        return -1;
    }

    /** Where the authority that starts at {@code from} ends: the first {@code /} or {@code ?}, or the end. */
    private static int authorityEnd(String target, int from) {
        for (int i = from; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c == '/' || c == '?') return i;
        }
        return target.length();
    }
}
