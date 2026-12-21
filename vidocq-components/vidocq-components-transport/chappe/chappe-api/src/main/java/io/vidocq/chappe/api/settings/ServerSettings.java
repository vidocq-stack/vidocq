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
package io.vidocq.chappe.api.settings;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntSupplier;

import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.Server;
import io.vidocq.chappe.api.WebSocketOrigins;

/**
 * What {@link ChappeSettings} say of the listeners of an application, read and checked once: a mistake in a key is an
 * exception here, before anything listens, and its message names the key as {@link ChappeSettings#name(String)}
 * writes it.
 *
 * <table>
 *   <caption>The keys</caption>
 *   <tr><th>Key</th><th>What it sets</th></tr>
 *   <tr><td>{@code listeners}</td><td>the names of the listeners, comma-separated ({@code default})</td></tr>
 *   <tr><td>{@code listener.<name>.host}, {@code .port}</td><td>where a listener binds ({@code 0.0.0.0}; 8080 for
 *       {@code default}, required for another one)</td></tr>
 *   <tr><td>{@code http.host}, {@code http.port}</td><td>aliases of {@code listener.default.host} and
 *       {@code .port} ({@link ChappeSettings#preferred(String, String)})</td></tr>
 *   <tr><td>{@code tls.*}, {@code https.host}, {@code https.port}</td><td>the {@code https} listener, which serves
 *       over TLS what {@code default} serves (port 8443); it exists once {@code tls.cert} and {@code tls.key}, or
 *       {@code tls.key-store}, are set</td></tr>
 *   <tr><td>{@code https.hsts.*}</td><td>its {@code Strict-Transport-Security} header</td></tr>
 *   <tr><td>{@code http.insecure-requests}</td><td>what {@code default} does next to {@code https}:
 *       {@code enabled}, {@code redirect} or {@code disabled}</td></tr>
 *   <tr><td>{@code listener.<name>.tls.*}, {@code .hsts.*}</td><td>the TLS of another listener</td></tr>
 *   <tr><td>{@code http.proxy.trusted}, {@code http.proxy.headers}</td><td>the reverse proxies {@code default} and
 *       {@code https} trust; {@code listener.<name>.proxy.*} for another listener</td></tr>
 *   <tr><td>{@code http.max-connections}, {@code http.max-connections-per-address},
 *       {@code http.stream-idle-timeout}, {@code http.http2-connection-window},
 *       {@code http.http2-stream-window}</td><td>the limits of every listener</td></tr>
 *   <tr><td>{@code http.h2c}</td><td>whether the plain listeners serve HTTP/2 with prior knowledge ({@code true})</td></tr>
 *   <tr><td>{@code websocket.allowed-origins}, {@code websocket.require-same-scheme}</td><td>the origins a
 *       WebSocket handshake may come from</td></tr>
 *   <tr><td>{@code http.mount.<name>.*}</td><td>the mounts ({@link MountSettings})</td></tr>
 * </table>
 */
public final class ServerSettings {

    /** The origins a WebSocket handshake may come from, besides the server's own. */
    static final String WEBSOCKET_ORIGINS = "websocket.allowed-origins";
    /** {@code true}, the default, makes the server's own origin match the scheme of the connection. */
    static final String WEBSOCKET_SAME_SCHEME = "websocket.require-same-scheme";

    static final String LISTENERS_KEY = "listeners";
    static final String HTTP_HOST = "http.host";
    static final String HTTP_PORT = "http.port";

    /** The host a listener binds when the settings name none. */
    private static final String DEFAULT_HOST = "0.0.0.0";
    /** The port of the {@value ListenerSettings#DEFAULT} listener when the settings name none. */
    private static final int DEFAULT_PORT = 8080;

    private static final int MAX_PORT = 65_535;

    private final ChappeSettings settings;
    private final WebSocketOrigins webSocketOrigins;
    private final List<ListenerSettings> listeners;
    private final ListenerSettings https;
    private final InsecureRequests insecureRequests;
    private final ServerLimits limits;
    /** {@value #HTTP2_CLEARTEXT_KEY}: whether the plain listeners serve HTTP/2 with prior knowledge. */
    private final boolean http2Cleartext;

    /**
     * Whether the plain listeners serve a client that opens with the HTTP/2 preface (h2c with prior knowledge):
     * {@code true}, the default, or {@code false}. TLS, where ALPN negotiates {@code h2}, is not affected.
     */
    static final String HTTP2_CLEARTEXT_KEY = "http.h2c";

    private ServerSettings(ChappeSettings settings) {
        this.settings = settings;
        this.webSocketOrigins = webSocketOrigins(settings);
        List<TlsConfiguration.Placed> placed = placed(settings);
        // The host of default, read whether listeners names it or not: an https listener next to other listeners
        // only binds where http.host says, not every address (BUG-20261221-42).
        String httpHost = defaultHost(settings);
        TlsConfiguration.Https ofHttps =
                TlsConfiguration.from(settings, httpHost).orElse(null);
        this.https = ofHttps == null
                ? null
                : new ListenerSettings(
                        ListenerSettings.HTTPS, ofHttps.host(), ofHttps.port(), new TlsSettings(ofHttps));
        Map<String, TlsConfiguration.Https> ownTls = TlsConfiguration.ofListeners(settings, placed);
        List<ListenerSettings> all = new ArrayList<>(placed.size());
        for (TlsConfiguration.Placed listener : placed) {
            TlsConfiguration.Https tls = ownTls.get(listener.name());
            all.add(new ListenerSettings(
                    listener.name(), listener.host(), listener.port(), tls == null ? null : new TlsSettings(tls)));
        }
        this.listeners = List.copyOf(all);
        // http.insecure-requests says something once there is an HTTPS listener, which it needs.
        this.insecureRequests = ofHttps == null ? InsecureRequests.ENABLED : InsecureRequests.from(settings);
        this.limits = ServerLimits.from(settings);
        this.http2Cleartext = Hsts.flag(settings, HTTP2_CLEARTEXT_KEY, true);
    }

    /**
     * Reads the listeners of {@code settings}: every key of the table above but the proxies and the mounts, which
     * {@link #proxies(String)} and {@link #mounts()} read when asked.
     *
     * @throws IllegalArgumentException naming the key, when a key is unknown or invalid, a file of the TLS material
     *         cannot be read, a password is wrong, or a key is set that needs key material the settings do not give
     * @throws IllegalStateException    when a listener other than {@value ListenerSettings#DEFAULT} has no port
     */
    public static ServerSettings read(ChappeSettings settings) {
        return new ServerSettings(settings);
    }

    /**
     * The listeners {@code listeners} names, in its order; {@value ListenerSettings#DEFAULT} alone when it is not
     * set. One of them speaks TLS when it has key material of its own.
     */
    public List<ListenerSettings> listeners() {
        return listeners;
    }

    /** The {@value ListenerSettings#HTTPS} listener; empty when the settings give no key material under {@code tls.}. */
    public Optional<ListenerSettings> https() {
        return Optional.ofNullable(https);
    }

    /**
     * What the {@value ListenerSettings#DEFAULT} listener does with plain HTTP next to the
     * {@value ListenerSettings#HTTPS} one; {@link InsecureRequests#ENABLED} when there is no such listener.
     */
    public InsecureRequests insecureRequests() {
        return insecureRequests;
    }

    /** The origins the WebSocket routes accept, for {@code Router.Builder.webSocketOrigins}. */
    public WebSocketOrigins webSocketOrigins() {
        return webSocketOrigins;
    }

    /**
     * The proxies the listener {@code listenerName} trusts: those of {@code http.proxy.*} for
     * {@value ListenerSettings#DEFAULT} and {@value ListenerSettings#HTTPS}, of {@code listener.<name>.proxy.*} for
     * another one, whether {@code listeners} names it or not.
     *
     * @return the proxies, empty when the listener trusts none
     * @throws IllegalArgumentException naming the key, when a key is unknown or invalid, the headers are set without
     *         the proxies, or a key of {@code listener.<name>.proxy.} is set for one of the two listeners of
     *         {@code http.proxy.*}
     */
    public Optional<TrustedProxySettings> proxies(String listenerName) {
        return ProxySettings.ofListener(settings, listenerName).map(TrustedProxySettings::new);
    }

    /**
     * Sets on {@code builder} the limits every listener applies: {@code http.max-connections},
     * {@code http.max-connections-per-address}, {@code http.stream-idle-timeout}, {@code http.http2-connection-window}
     * and {@code http.http2-stream-window}, Chappe's defaults for those that are not set; and
     * {@code http.h2c=false}, when set, as {@link Server.Builder#http2Cleartext(boolean)}.
     */
    public Server.Builder applyLimits(Server.Builder builder) {
        Server.Builder limited = limits.applyTo(builder);
        // Only when it changes something: a builder that predates the setting serves HTTP/2 over plain HTTP anyway.
        return http2Cleartext ? limited : limited.http2Cleartext(false);
    }

    /**
     * The mounts of the settings, the highest priority first.
     *
     * @throws IllegalStateException    when keys of a mount are set without its {@code .path}
     * @throws IllegalArgumentException when a {@code .priority} is not a number
     */
    public List<MountSettings> mounts() {
        return MountSettings.read(settings);
    }

    /**
     * What the {@value ListenerSettings#DEFAULT} listener serves under {@link InsecureRequests#REDIRECT}: a 308 to
     * the same URL on the {@value ListenerSettings#HTTPS} listener.
     *
     * @param httpsPort        the port the HTTPS listener bound, asked at each request
     * @param forwardedAsHttps what serves a request a trusted proxy forwarded as {@code https}, which is not
     *                         redirected; {@code null} when the listener trusts no proxy
     */
    public static Handler redirectToHttps(IntSupplier httpsPort, Handler forwardedAsHttps) {
        return new HttpsRedirect(httpsPort, forwardedAsHttps);
    }

    /**
     * One server per listener of the settings, all serving {@code handler}, for an application that uses Chappe
     * alone: each listener of {@link #listeners()}, and the {@value ListenerSettings#HTTPS} one. Each has the limits,
     * its TLS and its HSTS header, and sees a request as its trusted proxies forwarded it. Under
     * {@link InsecureRequests#REDIRECT} the {@value ListenerSettings#DEFAULT} listener redirects to the HTTPS one;
     * under {@link InsecureRequests#DISABLED} it is left out.
     *
     * @return the servers, not started
     * @throws IllegalArgumentException as {@link #proxies(String)}
     * @throws IllegalStateException    when {@code listeners} names a listener twice, or names one
     *         {@value ListenerSettings#HTTPS} while the settings give the HTTPS listener its key material: one
     *         server would replace the other, which would never start
     */
    public Listeners listen(Handler handler) {
        requireOneServerPerName();
        Map<String, Server> servers = new LinkedHashMap<>();
        Listeners group = new Listeners(servers);
        for (ListenerSettings listener : listeners) {
            boolean isDefault = ListenerSettings.DEFAULT.equals(listener.name());
            if (isDefault && insecureRequests == InsecureRequests.DISABLED) {
                continue;
            }
            Optional<TrustedProxySettings> trusted = proxies(listener.name());
            Handler served = handler;
            if (isDefault && insecureRequests == InsecureRequests.REDIRECT) {
                served =
                        redirectToHttps(() -> group.port(ListenerSettings.HTTPS), trusted.isPresent() ? handler : null);
            }
            servers.put(listener.name(), server(listener, served, trusted));
        }
        if (https != null) {
            servers.put(ListenerSettings.HTTPS, server(https, handler, proxies(ListenerSettings.HTTPS)));
        }
        return group;
    }

    /** Each listener has a name of its own, and none takes the name of the HTTPS listener of {@code tls.*}. */
    private void requireOneServerPerName() {
        Set<String> names = new HashSet<>();
        for (ListenerSettings listener : listeners) {
            if (!names.add(listener.name())) {
                throw new IllegalStateException(
                        "Listener '" + listener.name() + "' is named twice in " + settings.name(LISTENERS_KEY));
            }
        }
        if (https != null && names.contains(ListenerSettings.HTTPS)) {
            throw new IllegalStateException("Listener '" + ListenerSettings.HTTPS + "' is the HTTPS listener of "
                    + settings.name("https.*") + " and " + settings.name("tls.*") + "; give the listener of "
                    + settings.name(LISTENERS_KEY) + " another name");
        }
    }

    private Server server(ListenerSettings listener, Handler handler, Optional<TrustedProxySettings> trusted) {
        Handler served = listener.tls().map(tls -> tls.withHsts(handler)).orElse(handler);
        // Outermost: HSTS, the redirect to HTTPS and the handler all read the request the client sent.
        Handler seen = trusted.map(proxies -> proxies.apply(served)).orElse(served);
        Server.Builder builder = applyLimits(Server.builder())
                .host(listener.host())
                .port(listener.port())
                .handler(seen);
        trusted.ifPresent(proxies -> proxies.applyTo(builder));
        listener.tls().ifPresent(tls -> tls.applyTo(builder));
        return builder.build();
    }

    private static WebSocketOrigins webSocketOrigins(ChappeSettings settings) {
        String key = settings.name(WEBSOCKET_ORIGINS);
        WebSocketOrigins origins;
        try {
            origins = WebSocketOrigins.parse(settings.value(WEBSOCKET_ORIGINS).orElse(null))
                    .configuredBy(key);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(key + " is invalid: " + e.getMessage(), e);
        }
        // true or false, ignoring case; absent or blank is on; anything else is a failure that names the key.
        return Hsts.flag(settings, WEBSOCKET_SAME_SCHEME, true)
                ? origins.requireSameScheme(settings.name(WEBSOCKET_SAME_SCHEME))
                : origins;
    }

    /** Where each listener of {@value #LISTENERS_KEY} binds. */
    private static List<TlsConfiguration.Placed> placed(ChappeSettings settings) {
        List<String> names = new ArrayList<>();
        for (String raw : TlsMaterial.value(settings, LISTENERS_KEY)
                .orElse(ListenerSettings.DEFAULT)
                .split(",", -1)) {
            if (!raw.isBlank()) {
                names.add(raw.trim());
            }
        }
        List<TlsConfiguration.Placed> placed = new ArrayList<>(names.size());
        for (String name : names) {
            boolean isDefault = ListenerSettings.DEFAULT.equals(name);
            String portKey = TlsConfiguration.LISTENER_PREFIX + name + ".port";
            String host;
            if (isDefault) {
                host = defaultHost(settings);
                portKey = settings.preferred(portKey, HTTP_PORT);
            } else {
                host = TlsMaterial.value(settings, TlsConfiguration.LISTENER_PREFIX + name + ".host")
                        .orElse(DEFAULT_HOST);
            }
            Optional<String> port = TlsMaterial.value(settings, portKey);
            if (port.isEmpty() && !isDefault) {
                throw new IllegalStateException(
                        "Missing port configuration for listener '" + name + "' (" + settings.name(portKey) + ")");
            }
            placed.add(new TlsConfiguration.Placed(
                    name, host, port.isEmpty() ? DEFAULT_PORT : port(settings.name(portKey), port.get())));
        }
        return placed;
    }

    /**
     * The host of the {@value ListenerSettings#DEFAULT} listener: {@code listener.default.host} or its alias
     * {@value #HTTP_HOST}, as {@link ChappeSettings#preferred(String, String)} chooses; every address when neither
     * is set.
     */
    private static String defaultHost(ChappeSettings settings) {
        String hostKey =
                settings.preferred(TlsConfiguration.LISTENER_PREFIX + ListenerSettings.DEFAULT + ".host", HTTP_HOST);
        return TlsMaterial.value(settings, hostKey).orElse(DEFAULT_HOST);
    }

    private static int port(String key, String raw) {
        try {
            int port = Integer.parseInt(raw);
            if (port >= 0 && port <= MAX_PORT) {
                return port;
            }
        } catch (NumberFormatException _) {
            // reported below
        }
        throw new IllegalArgumentException(key + " must be a port, 0 to 65535, got '" + raw + "'");
    }
}
