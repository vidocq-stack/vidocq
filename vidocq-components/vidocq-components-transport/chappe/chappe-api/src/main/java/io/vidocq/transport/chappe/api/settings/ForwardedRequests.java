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

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.settings.ForwardedHeader.Element;
import io.vidocq.transport.chappe.api.settings.ForwardedHeader.Node;

/**
 * The handler of a listener that trusts proxies ({@link ProxySettings}): it hands the next one each request as its
 * client sent it to the first trusted proxy, so that the router and every stack on it (Servlet, REST, the redirect
 * to HTTPS, HSTS) read the same scheme, client address and host.
 *
 * <ul>
 *   <li><b>A peer that is not a trusted proxy</b> is the client: its request is handed over without any
 *       forwarding header ({@link #FORWARDING_HEADERS}), of either style, so that nothing downstream believes
 *       what a client wrote.</li>
 *   <li><b>A trusted proxy</b>: the chain of hops is walked from the nearest, the last written, over the trusted
 *       proxies, to the first hop that is not one: the client. Whatever is written before it was sent by the
 *       client and is not read. When every hop is trusted, the farthest is the client. A hop that hides its
 *       address ({@code unknown}, {@code _hidden}) or writes none ends the walk: the remote address is then the
 *       last proxy that could be named.</li>
 *   <li>The scheme and the host are those the proxy that saw the client wrote: the same element of
 *       {@code Forwarded}; for {@code X-Forwarded-Proto}, {@code -Host} and {@code -Port}, the value as far from
 *       the end as the client is in {@code X-Forwarded-For}, or the first one when the list is shorter (the
 *       proxies set these headers more often than they append to them).</li>
 *   <li>A value that cannot be read (a scheme other than {@code http} and {@code https}, a host that is no host,
 *       a port that is no port) is left out with a DEBUG log, and the request keeps what the connection says.</li>
 * </ul>
 *
 * <p>The host goes to the {@code Host} header, which every stack reads, and to {@link Request#uri()}; its port is
 * the forwarded one, left out when it is the default port of the scheme.
 */
final class ForwardedRequests implements Handler {

    private static final System.Logger LOG = System.getLogger(ForwardedRequests.class.getName());

    static final String X_FORWARDED_FOR = "X-Forwarded-For";
    static final String X_FORWARDED_PROTO = "X-Forwarded-Proto";
    static final String X_FORWARDED_HOST = "X-Forwarded-Host";
    static final String X_FORWARDED_PORT = "X-Forwarded-Port";
    static final String X_FORWARDED_PREFIX = "X-Forwarded-Prefix";

    /** The headers only a proxy writes: removed from the request of any other peer. */
    static final List<String> FORWARDING_HEADERS = List.of(
            ForwardedHeader.NAME,
            X_FORWARDED_FOR,
            X_FORWARDED_PROTO,
            X_FORWARDED_HOST,
            X_FORWARDED_PORT,
            X_FORWARDED_PREFIX);

    private static final String HOST = "Host";
    private static final String HTTP = "http";
    private static final String HTTPS = "https";

    private final ProxySettings settings;
    private final Handler next;

    ForwardedRequests(ProxySettings settings, Handler next) {
        this.settings = settings;
        this.next = next;
    }

    @Override
    public Response handle(Request request) throws Exception {
        return next.handle(view(request));
    }

    /** {@code request} as the next handler sees it. */
    Request view(Request request) {
        InetSocketAddress peer = request.remoteAddress();
        if (peer == null || !settings.trusted().contains(peer.getAddress())) {
            return withoutForwardingHeaders(request);
        }
        return switch (settings.style()) {
            case FORWARDED -> forwarded(request, peer);
            case X_FORWARDED -> xForwarded(request, peer);
        };
    }

    private Request forwarded(Request request, InetSocketAddress peer) {
        List<Element> elements = ForwardedHeader.parse(request.headers().all(ForwardedHeader.NAME));
        if (elements.isEmpty()) {
            return request;
        }
        Client client = client(elements.stream().map(Element::node).toList(), peer);
        Element said = elements.get(elements.size() - 1 - client.hops());
        return proxied(request, client.address(), new Said(said.proto(), said.host(), null), ForwardedHeader.NAME);
    }

    private Request xForwarded(Request request, InetSocketAddress peer) {
        Headers headers = request.headers();
        List<String> chain = values(headers, X_FORWARDED_FOR);
        List<String> protos = values(headers, X_FORWARDED_PROTO);
        List<String> hosts = values(headers, X_FORWARDED_HOST);
        List<String> ports = values(headers, X_FORWARDED_PORT);
        if (chain.isEmpty() && protos.isEmpty() && hosts.isEmpty() && ports.isEmpty()) {
            return request;
        }
        Client client = client(chain.stream().map(Node::parse).toList(), peer);
        Said said = new Said(at(protos, client.hops()), at(hosts, client.hops()), at(ports, client.hops()));
        return proxied(request, client.address(), said, "X-Forwarded");
    }

    /**
     * The client of a chain of hops.
     *
     * @param address the client, or the last hop that could be named
     * @param hops    how many trusted proxies the chain names after the client
     */
    private record Client(InetSocketAddress address, int hops) {}

    /**
     * What the proxy that saw the client wrote, unchecked.
     *
     * @param proto the scheme, or {@code null}
     * @param host  the host, or {@code null}
     * @param port  the port, or {@code null}
     */
    private record Said(String proto, String host, String port) {}

    /**
     * Walks {@code nodes} from the last one, over the trusted proxies.
     *
     * @param nodes the hops the proxies named, the nearest last
     * @param peer  the trusted proxy that sent the request
     */
    private Client client(List<Node> nodes, InetSocketAddress peer) {
        if (nodes.isEmpty()) {
            return new Client(peer, 0);
        }
        InetSocketAddress nearest = peer;
        int index = nodes.size() - 1;
        while (index > 0 && settings.trusted().contains(nodes.get(index).address())) {
            nearest = socket(nodes.get(index));
            index--;
        }
        Node node = nodes.get(index);
        if (node.malformed()) {
            LOG.log(
                    System.Logger.Level.DEBUG,
                    "A trusted proxy named a client that is no address: the remote"
                            + " address is the last hop that has one, {0}",
                    nearest.getAddress().getHostAddress());
        }
        return new Client(node.address() == null ? nearest : socket(node), nodes.size() - 1 - index);
    }

    private static InetSocketAddress socket(Node node) {
        return new InetSocketAddress(node.address(), node.port());
    }

    private static Request proxied(Request request, InetSocketAddress remote, Said said, String style) {
        String scheme = scheme(said.proto(), style).orElse(request.scheme());
        String received = request.headers().firstOrNull(HOST);
        String host = received;
        if (said.host() != null) {
            if (HttpsRedirect.hostOf(said.host()).isPresent()) {
                host = said.host().trim();
            } else {
                LOG.log(
                        System.Logger.Level.DEBUG,
                        "{0}: the host is not a host name or an address with an optional"
                                + " port, the Host header is kept",
                        style);
            }
        }
        if (said.port() != null) {
            host = withPort(host, said.port(), scheme, style);
        }
        Headers headers = Objects.equals(host, received) ? request.headers() : withHost(request.headers(), host);
        return new ProxiedRequest(request, remote, scheme, headers, true);
    }

    /** {@code http} or {@code https}, empty for no value or any other one; {@code ws} and {@code wss} are theirs. */
    private static Optional<String> scheme(String proto, String style) {
        if (proto == null) {
            return Optional.empty();
        }
        switch (proto.trim().toLowerCase(Locale.ROOT)) {
            case HTTP, "ws" -> {
                return Optional.of(HTTP);
            }
            case HTTPS, "wss" -> {
                return Optional.of(HTTPS);
            }
            default -> {
                LOG.log(
                        System.Logger.Level.DEBUG,
                        "{0}: the scheme is neither http nor https, the scheme of the" + " connection is kept",
                        style);
                return Optional.empty();
            }
        }
    }

    /** {@code host} on the forwarded port, left out when it is the default one of {@code scheme}. */
    private static String withPort(String host, String rawPort, String scheme, String style) {
        String value = rawPort.trim();
        Optional<String> name = host == null ? Optional.empty() : HttpsRedirect.hostOf(host);
        boolean digits =
                !value.isEmpty() && value.length() <= 5 && value.chars().allMatch(c -> c >= '0' && c <= '9');
        int port = digits ? Integer.parseInt(value) : -1;
        if (name.isEmpty() || port < 1 || port > 65_535) {
            LOG.log(
                    System.Logger.Level.DEBUG,
                    "{0}: the port is not a port, or the request names no host to put it"
                            + " on: the Host header is kept",
                    style);
            return host;
        }
        boolean defaultPort = port == (HTTPS.equals(scheme) ? 443 : 80);
        return defaultPort ? name.get() : name.get() + ":" + port;
    }

    /** {@code headers} with {@code host} as their only {@code Host}. */
    private static Headers withHost(Headers headers, String host) {
        Headers.Builder builder = Headers.builder();
        for (Headers.Entry entry : headers) {
            if (!HOST.equalsIgnoreCase(entry.name())) {
                builder.add(entry.name(), entry.value());
            }
        }
        return builder.add(HOST, host).build();
    }

    /** The values of a list header, over all its lines, in order. */
    private static List<String> values(Headers headers, String name) {
        List<String> values = new ArrayList<>();
        for (String line : headers.all(name)) {
            values.addAll(ForwardedHeader.cut(line, ','));
        }
        return values;
    }

    /** The value {@code hops} before the last one, the first one when the list is shorter, {@code null} when empty. */
    private static String at(List<String> values, int hops) {
        return values.isEmpty() ? null : values.get(Math.max(0, values.size() - 1 - hops));
    }

    /** {@code request} without the headers only a proxy writes; {@code request} itself when it has none. */
    private static Request withoutForwardingHeaders(Request request) {
        Headers headers = request.headers();
        if (FORWARDING_HEADERS.stream().noneMatch(headers::contains)) {
            return request;
        }
        Headers.Builder kept = Headers.builder();
        for (Headers.Entry entry : headers) {
            if (FORWARDING_HEADERS.stream().noneMatch(entry.name()::equalsIgnoreCase)) {
                kept.add(entry.name(), entry.value());
            }
        }
        return new ProxiedRequest(request, request.remoteAddress(), request.scheme(), kept.build(), false);
    }
}
