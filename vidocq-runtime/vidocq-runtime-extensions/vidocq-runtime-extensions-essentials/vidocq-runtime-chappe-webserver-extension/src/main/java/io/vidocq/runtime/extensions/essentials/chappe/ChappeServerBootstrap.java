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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.Router;
import io.vidocq.chappe.api.Server;
import io.vidocq.chappe.api.WebSocketOrigins;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.Suspendable;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Starts a {@link Server} Chappe by {@link ChappeListener} declared, after all
 * contributing extensions called {@link ChappeMountPoint#mount}.
 * <p>
 * Priority 10,000: runs after all contributors (REST, Servlet, etc.).
 * </p>
 * <p>
 * The listeners are those an extension declared with
 * {@link ChappeMountPoint#declareListener(ChappeListener, ListenerOptions)}, then those of the configuration,
 * each started once, in that order. Each one logs the address it bound, {@code http://127.0.0.1:43127/} for
 * a port {@code 0}, at INFO or, for a {@link ListenerOptions#quiet() quiet} one, at DEBUG; the address is
 * read once, after the start, and handed to {@link ListenerOptions#onBound() onBound}. A taken port fails
 * the boot, unless the declaration {@link ListenerOptions#anyPortWhenTaken() allows any port}: the listener
 * then binds a free port, with a WARNING naming both. A mount on a listener nothing declares fails the boot
 * before any listener starts ({@link UndeclaredListeners}).
 * </p>
 *
 * <h3>Configuration</h3>
 * <ul>
 *   <li>{@code vidocq.chappe.listeners} — CSV list of listeners (default: {@code default})</li>
 *   <li>{@code vidocq.chappe.listener.<name>.host} — host (default: {@code 0.0.0.0})</li>
 *   <li>{@code vidocq.chappe.listener.<name>.port} — port (default: 8080 for {@code default}, required otherwise)</li>
 *   <li>{@code vidocq.chappe.listener.<name>.tls.*} — the listener's own key material, the keys of
 *       {@code vidocq.tls.*}: it then speaks TLS (any listener but {@value ChappeListener#DEFAULT})</li>
 *   <li>{@code vidocq.chappe.listener.<name>.hsts.*} — the HSTS of such a listener, the keys of
 *       {@code vidocq.https.hsts.*} ({@link Hsts})</li>
 *   <li>{@code vidocq.https.*}, {@code vidocq.tls.*} and {@code vidocq.http.insecure-requests} — the
 *       {@value ChappeListener#HTTPS} listener, which serves the mounts of {@value ChappeListener#DEFAULT} over TLS,
 *       next to it or alone ({@link TlsConfiguration}); with {@code vidocq.http.insecure-requests=redirect} the
 *       {@value ChappeListener#DEFAULT} listener serves nothing itself and redirects every request to it
 *       ({@link HttpsRedirect}); {@code vidocq.https.hsts.*} adds a {@code Strict-Transport-Security} header to
 *       every response of the {@value ChappeListener#HTTPS} listener ({@link Hsts})</li>
 *   <li>{@code vidocq.http.proxy.*} — the reverse proxies the {@value ChappeListener#DEFAULT} and
 *       {@value ChappeListener#HTTPS} listeners trust to say the scheme, the client address and the host of a
 *       request, and {@code vidocq.chappe.listener.<name>.proxy.*} those of any other listener
 *       ({@link ProxySettings}, {@link ForwardedRequests}); none by default</li>
 *   <li>{@code vidocq.http.max-connections}, {@code vidocq.http.max-connections-per-address} and {@code
 *       vidocq.http.stream-idle-timeout} — the connection limit, the limit per client address (the trusted
 *       proxies of a listener exempt) and the gRPC stream idle bound of every listener, each on its own ({@link
 *       ServerLimits}); Chappe's defaults</li>
 *   <li>{@code vidocq.http.http2-connection-window} and {@code vidocq.http.http2-stream-window} — the HTTP/2 receive
 *       windows of every listener in bytes, 1 MiB and 512 KiB by default ({@link ServerLimits})</li>
 *   <li>{@value #WEBSOCKET_ORIGINS_KEY} and {@value #WEBSOCKET_SAME_SCHEME_KEY} — the origins the native WebSocket
 *       routes accept besides the server's own, and whether that one must have the scheme of the connection</li>
 *   <li>{@value #PORT_FILE} — internal to the test launchers of {@code @VidocqTest} and
 *       {@code @VidocqIntegrationTest}: the file the default listener writes the port it bound to</li>
 * </ul>
 */
public final class ChappeServerBootstrap implements VidocqExtension, Suspendable {

    private static final System.Logger LOG = System.getLogger(ChappeServerBootstrap.class.getName());
    private static final String LISTENER = "Chappe listener '";

    /**
     * Published aliases for the listener named {@code default}. They are the discoverable names —
     * the CLI ({@code vidocq run --port}), every scaffolded {@code vidocq.properties} and the
     * reference documentation all use them — so the runtime honours them rather than ignoring
     * them silently. Between an alias and the explicit {@code vidocq.chappe.listener.default.*} key,
     * the source of higher ordinal wins, and within one source the explicit key; the aliases back no
     * other listener.
     */
    static final String HTTP_HOST_ALIAS = "vidocq.http.host";
    static final String HTTP_PORT_ALIAS = "vidocq.http.port";

    /** The origins a native WebSocket handshake may come from, besides its own (Chappe {@code WebSocketOrigins}). */
    static final String WEBSOCKET_ORIGINS_KEY = "vidocq.websocket.allowed-origins";

    /**
     * {@code true} makes the server's own origin match the scheme of the connection on the native WebSocket routes
     * (Chappe {@code WebSocketOrigins.requireSameScheme()}), as by default; {@code false} compares host and port only.
     */
    static final String WEBSOCKET_SAME_SCHEME_KEY = "vidocq.websocket.require-same-scheme";

    /**
     * Internal: the file the default listener writes the port it bound to, once it listens and again after each
     * {@link #resume()}. The test launchers of {@code @VidocqTest} and {@code @VidocqIntegrationTest} set it, to
     * learn the port the system picked for port {@code 0} without depending on the logging configuration of the
     * application.
     */
    static final String PORT_FILE = "vidocq.chappe.listener.default.port-file";

    /** The host a listener binds when the configuration names none. */
    private static final String DEFAULT_HOST = "0.0.0.0";
    /** The port of the {@value ChappeListener#DEFAULT} listener when the configuration names none. */
    private static final int DEFAULT_PORT = 8080;

    private final List<Server> servers = new ArrayList<>();
    /** The value of {@link #PORT_FILE}, or {@code null}. */
    private String portFile;
    /** The address each listener bound, by name, read once after its start: a stopped server forgets it. */
    private final Map<String, InetSocketAddress> boundAddresses = new LinkedHashMap<>();
    private ChappeMountPoint mountPoint;
    /** The trusted proxies of the listeners that have some, by listener name. */
    private Map<String, ProxySettings> proxies = Map.of();
    /** The limits every listener's server applies. */
    private ServerLimits limits = ServerLimits.DEFAULTS;

    /** The listeners of {@link #servers}, same order: a restart records the address under the listener's name. */
    private final List<ChappeListener> serverListeners = new ArrayList<>();
    private boolean suspended;

    /**
     * Stops every listener, in reverse start order, so that a process snapshot finds no listening socket:
     * the accept loop of a live listener would keep its descriptor. Idempotent.
     */
    @Override
    public synchronized void suspend() {
        if (suspended) {
            return;
        }
        suspended = true;
        for (Server s : servers.reversed()) {
            s.stop();
        }
        LOG.log(System.Logger.Level.INFO, "Suspended " + servers.size() + " Chappe listener(s)");
    }

    /**
     * Starts every listener again, in start order, and records the address it bound: a listener configured
     * on port {@code 0} gets another port. Idempotent.
     */
    @Override
    public synchronized void resume() {
        if (!suspended) {
            return;
        }
        for (int i = 0; i < servers.size(); i++) {
            Server s = servers.get(i);
            s.start();
            recordBound(serverListeners.get(i), s.localAddress());
        }
        suspended = false;
        LOG.log(System.Logger.Level.INFO, "Resumed " + servers.size() + " Chappe listener(s)");
    }

    @Override
    public String name() {
        return "chappe-bootstrap";
    }

    @Override
    public int priority() {
        return 10_000;
    }

    @Override
    public java.util.Set<String> configKeys() {
        return java.util.Set.of(
                "vidocq.chappe.listeners",
                "vidocq.chappe.listener.*",
                HTTP_HOST_ALIAS,
                HTTP_PORT_ALIAS,
                // Claimed by ChappeMountConfigExtension, declared here so the shared vidocq.http.
                // namespace is audited as a whole rather than half-claimed.
                "vidocq.http.mount.*",
                WEBSOCKET_ORIGINS_KEY,
                WEBSOCKET_SAME_SCHEME_KEY,
                TlsConfiguration.HTTPS_PREFIX + "*",
                TlsConfiguration.TLS_PREFIX + "*",
                TlsConfiguration.INSECURE_REQUESTS,
                ServerLimits.MAX_CONNECTIONS_KEY,
                ServerLimits.MAX_CONNECTIONS_PER_ADDRESS_KEY,
                ServerLimits.STREAM_IDLE_TIMEOUT_KEY,
                ServerLimits.HTTP2_CONNECTION_WINDOW_KEY,
                ServerLimits.HTTP2_STREAM_WINDOW_KEY,
                ProxySettings.HTTP_PREFIX + "*");
    }

    @Override
    public void onStart(ExtensionContext context) {
        this.mountPoint = ChappeMountPoint.instance();
        mountPoint.webSocketOrigins(webSocketOrigins(context.config()));
        this.portFile = context.config().getValue(PORT_FILE, String.class).orElse(null);

        // after the extensions' own listeners: a name the configuration shares with one of them fails here
        List<ChappeListener> configured = resolveListeners(context.config());
        for (ChappeListener l : configured) {
            mountPoint.declareListener(l);
        }
        TlsConfiguration.Https https = httpsListener(context.config(), configured);
        // A listener of the configuration with key material of its own, vidocq.chappe.listener.<name>.tls.*
        Map<String, TlsConfiguration.Https> ownTls = TlsConfiguration.ofListeners(context.config(), configured);
        mountPoint.freeze();
        UndeclaredListeners.check(mountPoint, context.config(), https != null);
        // Read before any server starts, as the TLS keys: a mistake fails the boot with nothing listening.
        this.proxies = proxies(context.config(), https != null);
        this.limits = ServerLimits.from(context.config());

        for (Runnable h : mountPoint.beforeStartHooks()) {
            runHookSilently(h, "beforeStart");
        }

        // vidocq.http.insecure-requests says something once there is an HTTPS listener, which it needs.
        InsecureRequests insecure = https == null ? InsecureRequests.ENABLED : InsecureRequests.from(context.config());
        Router defaultRouter = null;
        for (ChappeMountPoint.Declaration d : mountPoint.declarations()) {
            Router router = mountPoint.buildRouter(d.listener().name());
            if (ChappeListener.DEFAULT.equals(d.listener().name())) {
                defaultRouter = router;
                startDefault(d, router, insecure);
            } else {
                start(d.listener(), d.options(), withHsts(router, ownTls.get(d.listener().name())),
                        ownTls.get(d.listener().name()));
            }
        }
        if (https != null) {
            // The same router as the default listener: one set of routes, two transports.
            Router router = defaultRouter != null ? defaultRouter : mountPoint.buildRouter(ChappeListener.DEFAULT);
            start(new ChappeListener(ChappeListener.HTTPS, https.host(), https.port(), true), ListenerOptions.DEFAULTS,
                    withHsts(router, https), https);
        }
    }

    /** Starts the {@value ChappeListener#DEFAULT} listener, or not, as {@code vidocq.http.insecure-requests} says. */
    private void startDefault(ChappeMountPoint.Declaration declaration, Router router, InsecureRequests insecure) {
        switch (insecure) {
            case ENABLED -> start(declaration.listener(), declaration.options(), router, null);
            case REDIRECT -> startRedirecting(declaration, router);
            case DISABLED -> LOG.log(System.Logger.Level.DEBUG, LISTENER + declaration.listener().name()
                    + "' is not started: its mounts are served over HTTPS only (" + InsecureRequests.KEY
                    + "=disabled)");
        }
    }

    /**
     * Starts the {@value ChappeListener#DEFAULT} listener as a redirect to the {@value ChappeListener#HTTPS} one:
     * the port is asked at each request, since the HTTPS listener starts after it and binds another port 0 after a
     * resume. With trusted proxies, {@code router} serves the requests one of them forwarded as {@code https}.
     */
    private void startRedirecting(ChappeMountPoint.Declaration declaration, Router router) {
        ChappeMountPoint bound = mountPoint;
        bound.recordRedirecting(declaration.listener().name());
        Handler forwardedAsHttps = proxies.containsKey(declaration.listener().name()) ? router : null;
        start(declaration.listener(), declaration.options(),
                new HttpsRedirect(() -> bound.boundPort(ChappeListener.HTTPS).orElse(-1), forwardedAsHttps), null);
        LOG.log(System.Logger.Level.INFO, LISTENER + declaration.listener().name() + "' redirects every request to"
                + " the '" + ChappeListener.HTTPS + "' listener (" + InsecureRequests.KEY + "=redirect)");
    }

    /**
     * The HTTPS listener of the configuration, or {@code null}; read before any server starts, so that a mistake in
     * its keys fails the boot with nothing listening.
     *
     * @throws IllegalStateException when another listener is named {@value ChappeListener#HTTPS}
     */
    private TlsConfiguration.Https httpsListener(VidocqConfig config, List<ChappeListener> configured) {
        String httpHost = configured.stream().filter(l -> ChappeListener.DEFAULT.equals(l.name()))
                .map(ChappeListener::host).findFirst().orElse(DEFAULT_HOST);
        TlsConfiguration.Https https = TlsConfiguration.from(config, httpHost).orElse(null);
        boolean nameTaken = mountPoint.declarations().stream()
                .anyMatch(d -> ChappeListener.HTTPS.equals(d.listener().name()));
        if (https != null && nameTaken) {
            throw new IllegalStateException(LISTENER + ChappeListener.HTTPS + "' is the HTTPS listener of "
                    + "vidocq.https.* and vidocq.tls.*; give the other listener another name");
        }
        return https;
    }

    /**
     * Starts one listener, on a free port when its own is taken and its options allow it, then says where.
     *
     * @param served what answers its requests, behind the view of its trusted proxies when it has some
     * @param tls the TLS settings of the {@value ChappeListener#HTTPS} listener, or of a listener of the configuration
     *        with key material of its own, {@code null} for plain HTTP
     */
    private void start(ChappeListener declared, ListenerOptions options, Handler served, TlsConfiguration.Https tls) {
        // What it speaks decides its URL: a declaration that asks for TLS without TLS settings is served plain.
        ChappeListener l = declared.tls() == (tls != null) ? declared
                : new ChappeListener(declared.name(), declared.host(), declared.port(), tls != null);
        ProxySettings trusted = proxies.get(declared.name());
        // Outermost: HSTS, the redirect to HTTPS and the router all read the request the client sent.
        Handler handler = trusted == null ? served : trusted.apply(served);
        Server server;
        boolean fellBack = false;
        try {
            server = startServer(l, l.port(), options, handler, tls, trusted);
        } catch (RuntimeException failed) {
            if (!options.anyPortWhenTaken() || l.port() == 0 || !portTaken(failed)) {
                throw failed;
            }
            try {
                server = startServer(l, 0, options, handler, tls, trusted);
            } catch (RuntimeException alsoFailed) {
                failed.addSuppressed(alsoFailed);
                throw failed;
            }
            fellBack = true;
        }
        servers.add(server);
        serverListeners.add(l);
        InetSocketAddress bound = server.localAddress();
        recordBound(l, bound);
        recordTls(l, tls);
        if (trusted != null) {
            mountPoint.recordProxies(l.name(), trusted.describe());
        }

        if (fellBack) {
            LOG.log(System.Logger.Level.WARNING, LISTENER + l.name() + "': port " + l.port()
                    + " is taken, listening on port " + bound.getPort() + " instead");
        }
        LOG.log(options.quiet() ? System.Logger.Level.DEBUG : System.Logger.Level.INFO,
                LISTENER + l.name() + "' started on " + ChappeListener.url(bound, l.tls()));

        if (options.onBound() != null) {
            try {
                options.onBound().accept(bound);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING,
                        LISTENER + l.name() + "': its onBound callback failed", e);
            }
        }
    }

    /**
     * The trusted proxies of each declared listener and of the {@value ChappeListener#HTTPS} one, by listener name:
     * those that trust some. A range that holds every address is allowed, and said at WARNING: any client can
     * then write the scheme, the address and the host the application reads.
     *
     * @throws IllegalArgumentException as {@link ProxySettings#ofListener}
     */
    private Map<String, ProxySettings> proxies(VidocqConfig config, boolean https) {
        List<String> names = new ArrayList<>();
        mountPoint.declarations().forEach(d -> names.add(d.listener().name()));
        if (https) {
            names.add(ChappeListener.HTTPS);
        }
        Map<String, ProxySettings> byName = new LinkedHashMap<>();
        for (String name : names) {
            ProxySettings.ofListener(config, name).ifPresent(settings -> {
                byName.put(name, settings);
                if (settings.trusted().trustsEveryAddress()) {
                    LOG.log(System.Logger.Level.WARNING, LISTENER + name + "' trusts every address as a proxy ("
                            + settings.trusted().describe() + "): any client can set the scheme, the address and the"
                            + " host its requests are seen with");
                }
            });
        }
        return byName;
    }

    /** {@code router}, adding the HSTS header of {@code tls} when it has one, or {@code router} itself. */
    private static Handler withHsts(Handler router, TlsConfiguration.Https tls) {
        // HSTS goes over TLS only: a browser ignores it over plain HTTP (RFC 6797 section 7.2).
        return tls == null || tls.hsts() == null ? router : tls.hsts().apply(router);
    }

    /** Records what a started TLS listener speaks and the HSTS header it sends, for the startup report. */
    private void recordTls(ChappeListener listener, TlsConfiguration.Https tls) {
        if (tls == null) {
            return;
        }
        mountPoint.recordTls(listener.name(), TlsMaterial.describe(tls.sslContext()));
        if (tls.hsts() != null) {
            mountPoint.recordHsts(listener.name(), tls.hsts().header());
        }
    }

    /** Records the address a listener bound, and writes the port of the default one to {@link #PORT_FILE}, if set. */
    private void recordBound(ChappeListener listener, InetSocketAddress bound) {
        String name = listener.name();
        boundAddresses.put(name, bound);
        mountPoint.recordBound(name, bound, listener.tls());
        if (portFile != null && ChappeListener.DEFAULT.equals(name)) {
            writePort(portFile, bound.getPort());
        }
    }

    /**
     * Writes {@code port} to {@code file} in one move, so that a reader finds either no port or the whole of it.
     * Never fails the start: the file is for a test launcher, which times out without it.
     */
    private static void writePort(String file, int port) {
        try {
            Path target = Path.of(file).toAbsolutePath();
            Path tmp = Files.createTempFile(target.getParent(), ".vidocq-port", ".tmp");
            try {
                Files.writeString(tmp, port + "\n");
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException | RuntimeException failed) {
            LOG.log(System.Logger.Level.WARNING, LISTENER + ChappeListener.DEFAULT + "': cannot write its port " + port
                    + " to " + file + ": " + failed);
        }
    }

    private Server startServer(ChappeListener l, int port, ListenerOptions options, Handler router,
                               TlsConfiguration.Https tls, ProxySettings trusted) {
        Server.Builder builder = limits.applyTo(Server.builder())
                .host(l.host())
                .port(port)
                .handler(router);
        if (trusted != null) {
            // A proxy's address carries every client it forwards: the limit per address is for the others.
            builder.exemptFromAddressLimit(trusted.trusted()::contains);
        }
        if (tls != null) {
            // Chappe negotiates h2 then http/1.1 by ALPN unless told otherwise.
            builder.tls(tls.sslContext(), tls.clientAuth());
        }
        if (options.shutdownGracePeriod() != null) {
            builder.shutdownGracePeriod(options.shutdownGracePeriod());
        }
        Server server = builder.build();
        server.start();
        return server;
    }

    /** Whether a start failed because the address is in use, which Chappe reports only as its cause. */
    private static boolean portTaken(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof BindException) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onStop() {
        // Taken once: a second onStop finds no mount point and runs no hook again.
        ChappeMountPoint stopping = mountPoint;
        mountPoint = null;
        if (stopping != null) {
            // Before any server stops: the listeners still serve, so a hook can reach the peers.
            // Last registered first, as the extensions stop.
            for (Runnable h : stopping.beforeStopHooks().reversed()) {
                runHookSilently(h, "beforeStop");
            }
        }
        List<Server> started = new ArrayList<>(servers);
        for (Server s : started.reversed()) {
            try {
                s.stop();
            } catch (Exception e) {
                LOG.log(System.Logger.Level.ERROR, "Error stopping Chappe server", e);
            }
        }
        servers.clear();
        serverListeners.clear();
        suspended = false;
        proxies = Map.of();
        boundAddresses.clear();
        if (stopping != null) {
            stopping.clearBound();
        }

        if (stopping != null) {
            for (Runnable h : stopping.afterStopHooks()) {
                runHookSilently(h, "afterStop");
            }
        }
        ChappeMountPoint.uninstall();
    }

    private static WebSocketOrigins webSocketOrigins(VidocqConfig config) {
        String value = config.getValue(WEBSOCKET_ORIGINS_KEY, String.class).orElse(null);
        WebSocketOrigins origins;
        try {
            origins = WebSocketOrigins.parse(value).configuredBy(WEBSOCKET_ORIGINS_KEY);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(WEBSOCKET_ORIGINS_KEY + " is invalid: " + e.getMessage(), e);
        }
        // true or false, ignoring case; absent or blank is on; anything else stops the start, naming the key.
        return Hsts.flag(config, WEBSOCKET_SAME_SCHEME_KEY, true)
                ? origins.requireSameScheme(WEBSOCKET_SAME_SCHEME_KEY) : origins;
    }

    List<ChappeListener> resolveListeners(VidocqConfig config) {
        List<String> names = config.getValues("vidocq.chappe.listeners", String.class);
        if (names.isEmpty()) {
            names = List.of(ChappeListener.DEFAULT);
        }
        List<ChappeListener> out = new ArrayList<>(names.size());
        for (String raw : names) {
            String name = raw.trim();
            if (name.isEmpty()) continue;
            boolean isDefault = ChappeListener.DEFAULT.equals(name);
            String hostKey = "vidocq.chappe.listener." + name + ".host";
            String portKey = "vidocq.chappe.listener." + name + ".port";
            if (isDefault) {
                hostKey = keyOrAlias(config, hostKey, HTTP_HOST_ALIAS);
                portKey = keyOrAlias(config, portKey, HTTP_PORT_ALIAS);
            }

            String host = config.getValue(hostKey, String.class).orElse(DEFAULT_HOST);
            Optional<Integer> port = config.getValue(portKey, Integer.class);
            if (port.isEmpty() && !isDefault) {
                throw new IllegalStateException(
                        "Missing port configuration for listener '" + name + "' (" + portKey + ")");
            }
            out.add(ChappeListener.http(name, host, checkedPort(portKey, port.orElse(DEFAULT_PORT))));
        }
        return out;
    }

    private static int checkedPort(String key, int port) {
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException(key + " must be a port, 0 to 65535, got '" + port + "'");
        }
        return port;
    }

    /**
     * {@code key}, or its {@code alias}, whichever the source of highest ordinal sets: the alias
     * of the system properties outranks the key of the application's {@code vidocq.properties}, as any other key
     * would. Within one source the key wins, being the more specific. A configuration that lists no source keeps
     * the key first (BUG-20261105-02).
     */
    private static String keyOrAlias(VidocqConfig config, String key, String alias) {
        boolean aliasFirst = aliasSetHigher(config, key, alias);
        String first = aliasFirst ? alias : key;
        String second = aliasFirst ? key : alias;
        return config.getValue(first).isPresent() ? first : second;
    }

    /** Whether the source of highest ordinal that sets {@code key} or {@code alias} sets the alias and not the key. */
    private static boolean aliasSetHigher(VidocqConfig config, String key, String alias) {
        for (ConfigSource source : config.getConfigSources()) {
            if (source.getValue(key) != null) {
                return false;
            }
            if (source.getValue(alias) != null) {
                return true;
            }
        }
        return false;
    }

    /** The servers started, in start order (tests). */
    List<Server> servers() {
        return List.copyOf(servers);
    }

    /** The address each listener bound, by name, in start order (tests). */
    Map<String, InetSocketAddress> boundAddresses() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(boundAddresses));
    }

    private static void runHookSilently(Runnable r, String phase) {
        try {
            r.run();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Chappe " + phase + " hook failed", e);
        }
    }
}
