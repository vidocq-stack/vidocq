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
package io.vidocq.transport.chappe.api.settings;

import java.util.Optional;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

/**
 * The handler of the plain HTTP listener under {@code http.insecure-requests=redirect}: every request is
 * answered with a {@code 308 Permanent Redirect} to the same URL over HTTPS, so that a client sends the same method
 * and body again. Nothing of the application is reached over plain HTTP.
 *
 * <p>The host of the target is the one the client named in its {@code Host} header, so a client can only redirect
 * itself; the port is the one the HTTPS listener bound, left out for 443. A request whose host or target could not
 * be copied safely into a {@code Location} header gets {@code 400}.
 *
 * <p>On a listener that trusts proxies ({@link ProxySettings}), a request a trusted proxy forwarded as
 * {@code https} already came over HTTPS as far as the proxy: it is served. One forwarded as {@code http} is
 * redirected to the forwarded host on the default HTTPS port: the clients reach the proxy, whose port is not the
 * one the HTTPS listener bound.
 */
final class HttpsRedirect implements Handler {

    private static final int DEFAULT_HTTPS_PORT = 443;
    private static final int MAX_HOST_LENGTH = 253;

    private final IntSupplier httpsPort;
    private final Handler forwardedAsHttps;

    /** @param httpsPort the port the HTTPS listener is bound to now, anything below 1 when it is not listening */
    HttpsRedirect(IntSupplier httpsPort) {
        this(httpsPort, null);
    }

    /**
     * @param httpsPort        the port the HTTPS listener is bound to now, anything below 1 when it is not listening
     * @param forwardedAsHttps what serves a request a trusted proxy forwarded as {@code https}, {@code null} on a
     *                         listener that trusts no proxy
     */
    HttpsRedirect(IntSupplier httpsPort, Handler forwardedAsHttps) {
        this.httpsPort = httpsPort;
        this.forwardedAsHttps = forwardedAsHttps;
    }

    @Override
    public Response handle(Request request) throws Exception {
        boolean forwarded = request instanceof ProxiedRequest proxied && proxied.forwarded();
        if (forwarded && forwardedAsHttps != null && request.isSecure()) {
            return forwardedAsHttps.handle(request);
        }
        int port = forwarded ? DEFAULT_HTTPS_PORT : httpsPort.getAsInt();
        if (port < 1) {
            return refuse(StatusCode.SERVICE_UNAVAILABLE, "The HTTPS listener is not listening.");
        }
        Optional<String> host = request.header("Host").flatMap(HttpsRedirect::hostOf);
        String path = request.path();
        String query = request.query();
        // The path must start with '/', or "https://host:port" + "@evil/x" would make the host userinfo.
        if (host.isEmpty()
                || path == null
                || !path.startsWith("/")
                || !isPrintable(path)
                || (query != null && !isPrintable(query))) {
            return refuse(
                    StatusCode.BAD_REQUEST,
                    "This server answers over HTTPS only, and the request names no"
                            + " host or target it can redirect to.");
        }
        String location = "https://" + host.get() + (port == DEFAULT_HTTPS_PORT ? "" : ":" + port) + path
                + (query == null ? "" : "?" + query);
        return Response.builder()
                .status(StatusCode.PERMANENT_REDIRECT)
                .header("Location", location)
                .build();
    }

    private static Response refuse(StatusCode status, String reason) {
        return Response.builder()
                .status(status)
                .header("Content-Type", "text/plain; charset=utf-8")
                .body(reason)
                .build();
    }

    /**
     * The host of a {@code Host} header, without its port: a host name or an IPv4 address (letters, digits,
     * {@code '.'} and {@code '-'}), or a bracketed IPv6 literal (hexadecimal digits, {@code ':'} and {@code '.'}).
     * Empty for anything else: no userinfo, path, space or CR/LF can reach the {@code Location} header.
     */
    static Optional<String> hostOf(String header) {
        String value = header.trim();
        int end;
        if (value.startsWith("[")) {
            end = value.indexOf(']') + 1;
            if (end < 4 || !allMatch(value, 1, end - 1, HttpsRedirect::isIpv6Char)) {
                return Optional.empty();
            }
        } else {
            int colon = value.indexOf(':');
            end = colon < 0 ? value.length() : colon;
            if (end == 0 || end > MAX_HOST_LENGTH || !allMatch(value, 0, end, HttpsRedirect::isHostChar)) {
                return Optional.empty();
            }
        }
        return isPortSuffix(value, end) ? Optional.of(value.substring(0, end)) : Optional.empty();
    }

    /** Whether what follows the host is nothing, or {@code ':'} and at most five digits. */
    private static boolean isPortSuffix(String value, int from) {
        if (from == value.length()) {
            return true;
        }
        return value.charAt(from) == ':'
                && value.length() - from <= 6
                && allMatch(value, from + 1, value.length(), c -> c >= '0' && c <= '9');
    }

    private static boolean allMatch(String s, int from, int to, IntPredicate test) {
        for (int i = from; i < to; i++) {
            if (!test.test(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHostChar(int c) {
        return isAlphanumeric(c) || c == '.' || c == '-';
    }

    private static boolean isIpv6Char(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
    }

    private static boolean isAlphanumeric(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /** No space, control character or non-ASCII character: the raw target is copied into a header as is. */
    private static boolean isPrintable(String s) {
        return allMatch(s, 0, s.length(), c -> c > 0x20 && c < 0x7f);
    }
}
