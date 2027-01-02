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
package io.vidocq.microprofile.cyrano.internal;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * How a client follows the redirections of a service ({@code followRedirects}). Cyrano follows them itself, and the
 * JDK client never does: the JDK decides alone which headers go to the next address, and offers no way to refuse an
 * address.
 *
 * <ul>
 *   <li>at most {@value #MAX_HOPS} redirections are followed; a sixth fails the call;</li>
 *   <li>a redirection from {@code https} to {@code http}, to another scheme than these two, without a
 *       {@code Location} or with one that is not an address is not followed: the redirection is the answer;</li>
 *   <li>the request of the next address keeps its headers, except that a hop to another origin (scheme, host and
 *       port) drops {@code Authorization}, {@code Cookie}, {@code Proxy-Authorization} and the headers of the
 *       inbound request the client propagated;</li>
 *   <li>{@code 301} and {@code 302} of a {@code POST}, and {@code 303} of any method but {@code HEAD}, are repeated as
 *       a {@code GET} without a body; {@code 307} and {@code 308} repeat the method and the body;</li>
 *   <li>{@value #SAME_ORIGIN_ONLY_PROPERTY} refuses a redirection to another origin;
 *       {@value #REFUSE_PRIVATE_ADDRESSES_PROPERTY} refuses a redirection to another origin whose host is, or
 *       resolves to, a loopback, link-local, private or unspecified address. A refusal fails the call with an
 *       {@link IOException}.</li>
 * </ul>
 */
final class CyranoRedirects {

    /** The client property that refuses a redirection to another origin. */
    static final String SAME_ORIGIN_ONLY_PROPERTY = "io.vidocq.cyrano.redirects.same-origin-only";

    /** The client property that refuses a redirection to a loopback, link-local or private address. */
    static final String REFUSE_PRIVATE_ADDRESSES_PROPERTY = "io.vidocq.cyrano.redirects.refuse-private-addresses";

    private static final String HTTP = "http";
    private static final String HTTPS = "https";

    /** The number of redirections a call follows. */
    static final int MAX_HOPS = 5;

    /** What a hop to another origin drops, besides the headers the client propagated from the inbound request. */
    private static final Set<String> CREDENTIAL_HEADERS = Set.of("authorization", "cookie", "proxy-authorization");

    /** Nothing is followed. */
    static final CyranoRedirects NONE = new CyranoRedirects(false, false, false);

    private final boolean follow;
    private final boolean sameOriginOnly;
    private final boolean refusePrivateAddresses;

    private CyranoRedirects(boolean follow, boolean sameOriginOnly, boolean refusePrivateAddresses) {
        this.follow = follow;
        this.sameOriginOnly = sameOriginOnly;
        this.refusePrivateAddresses = refusePrivateAddresses;
    }

    /**
     * @throws IllegalArgumentException if a setting is neither a boolean nor {@code "true"} or {@code "false"}
     */
    static CyranoRedirects of(CyranoClientConfiguration configuration) {
        if (!configuration.isFollowRedirects()) {
            return NONE;
        }
        return new CyranoRedirects(true, flag(configuration, SAME_ORIGIN_ONLY_PROPERTY),
                flag(configuration, REFUSE_PRIVATE_ADDRESSES_PROPERTY));
    }

    private static boolean flag(CyranoClientConfiguration configuration, String name) {
        Object value = configuration.getProperty(name);
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof CharSequence text) {
            String normalized = text.toString().strip().toLowerCase(Locale.ROOT);
            if ("true".equals(normalized) || "false".equals(normalized)) {
                return Boolean.parseBoolean(normalized);
            }
        }
        throw new IllegalArgumentException("The client property " + name + " must be true or false: " + value);
    }

    /** Whether redirections are followed at all. */
    boolean follows() {
        return follow;
    }

    /**
     * The body of an answer the client is going to follow is not read: it is the answer of another address that
     * counts.
     */
    <T> HttpResponse.BodyHandler<T> guard(HttpRequest sent, HttpResponse.BodyHandler<T> body) {
        return info -> target(sent, info.statusCode(), info.headers()).isPresent()
                ? HttpResponse.BodySubscribers.replacing(null)
                : body.apply(info);
    }

    /**
     * The request to send next, or {@code null} when {@code response} is the answer.
     *
     * @param followed   the redirections followed so far
     * @param propagated the lower-case names of the headers the client took from the inbound request
     * @throws IOException if the response is one more redirection than the client follows, or a setting refuses it
     */
    HttpRequest followUp(HttpRequest sent, HttpResponse<?> response, int followed, Set<String> propagated)
            throws IOException {
        if (!follow) {
            return null;
        }
        Optional<URI> target = target(sent, response.statusCode(), response.headers());
        if (target.isEmpty()) {
            return null;
        }
        if (followed >= MAX_HOPS) {
            throw new IOException("Too many redirections: the client follows at most " + MAX_HOPS);
        }
        return next(sent, response.statusCode(), target.get(), propagated);
    }

    /** The address a redirection leads to, when the client follows it. */
    Optional<URI> target(HttpRequest sent, int status, HttpHeaders headers) {
        if (!follow || !isRedirection(status)) {
            return Optional.empty();
        }
        String location = headers.firstValue("Location").map(String::strip).orElse("");
        if (location.isEmpty()) {
            return Optional.empty();
        }
        URI target;
        try {
            target = sent.uri().resolve(location);
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
        String scheme = target.getScheme();
        boolean web = HTTP.equalsIgnoreCase(scheme) || HTTPS.equalsIgnoreCase(scheme);
        boolean downgrade = HTTPS.equalsIgnoreCase(sent.uri().getScheme()) && HTTP.equalsIgnoreCase(scheme);
        return web && !downgrade && target.getHost() != null ? Optional.of(target) : Optional.empty();
    }

    private static boolean isRedirection(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private HttpRequest next(HttpRequest sent, int status, URI target, Set<String> propagated) throws IOException {
        boolean sameOrigin = sameOrigin(sent.uri(), target);
        if (!sameOrigin) {
            refuseIfNotAllowed(sent.uri(), target);
        }
        String method = sent.method();
        boolean repeatedAsGet = switch (status) {
            case 301, 302 -> "POST".equals(method);
            case 303 -> !"HEAD".equals(method);
            default -> false;
        };
        HttpRequest.Builder next = HttpRequest.newBuilder(sent,
                (name, _) -> keep(name, sameOrigin, propagated) && !(repeatedAsGet && isEntityHeader(name)));
        next.uri(target);
        // A 303, or a 301 or 302 of a POST, is repeated as a GET, without its body
        return (repeatedAsGet ? next.GET() : next).build();
    }

    private static boolean keep(String name, boolean sameOrigin, Set<String> propagated) {
        if (sameOrigin) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return !CREDENTIAL_HEADERS.contains(lower) && !propagated.contains(lower);
    }

    private static boolean isEntityHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("content-type") || lower.equals("content-encoding") || lower.equals("content-language");
    }

    private void refuseIfNotAllowed(URI from, URI to) throws IOException {
        if (sameOriginOnly) {
            throw new IOException("A redirection from " + origin(from) + " to " + origin(to)
                    + " is refused (client property " + SAME_ORIGIN_ONLY_PROPERTY + ")");
        }
        if (refusePrivateAddresses && leadsToPrivateAddress(to)) {
            throw new IOException("A redirection from " + origin(from) + " to " + origin(to)
                    + ", a loopback, link-local or private address, is refused (client property "
                    + REFUSE_PRIVATE_ADDRESSES_PROPERTY + ")");
        }
    }

    /** Whether one of the addresses of the host of {@code uri} is not one of the public network. */
    private static boolean leadsToPrivateAddress(URI uri) {
        String host = uri.getHost();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (isNotPublic(address)) {
                    return true;
                }
            }
        } catch (UnknownHostException _) {
            // The connection fails on its own: there is nothing to refuse.
        }
        return false;
    }

    /**
     * Loopback, unspecified, link-local and private addresses: {@code 127.0.0.0/8}, {@code ::1}, {@code 0.0.0.0},
     * {@code ::}, {@code 169.254.0.0/16}, {@code fe80::/10}, {@code 10.0.0.0/8}, {@code 172.16.0.0/12},
     * {@code 192.168.0.0/16}, {@code fc00::/7}, and the shared address space {@code 100.64.0.0/10}.
     */
    static boolean isNotPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 16) {
            return (bytes[0] & 0xfe) == 0xfc;
        }
        return (bytes[0] & 0xff) == 100 && (bytes[1] & 0xc0) == 64;
    }

    /** Scheme, host and port, the default port of the scheme when the address has none (RFC 6454). */
    static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && port(a) == port(b);
    }

    private static int port(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return HTTPS.equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** The origin of an address, for a message: no path, query or user information, which may hold a secret. */
    private static String origin(URI uri) {
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getHost() + ":" + port(uri);
    }
}
