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

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.transport.chappe.api.settings.InsecureRequests;
import io.vidocq.transport.chappe.api.settings.ListenerSettings;
import io.vidocq.transport.chappe.api.settings.ServerSettings;
import io.vidocq.transport.chappe.api.settings.TlsSettings;
import io.vidocq.transport.chappe.api.settings.TrustedProxySettings;
import io.vidocq.transport.chappe.websocket.WebSocketOrigins;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.Suspendable;
import io.vidocq.runtime.spi.VidocqExtension;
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
 * <p>Chappe reads and checks the settings of the listeners itself ({@code ServerSettings} of {@code chappe-api}), from
 * the configuration of the application as {@link VidocqChappeSettings} names its keys: {@code vidocq.http.*},
 * {@code vidocq.https.*}, {@code vidocq.tls.*}, {@code vidocq.websocket.*}, and {@code vidocq.chappe.listeners} and
 * {@code vidocq.chappe.listener.<name>.*} for Chappe's {@code listeners} and {@code listener.<name>.*}. What this
 * class adds is the runtime's:</p>
 * <ul>
 *   <li>the listeners an extension declared, and the mounts of {@link ChappeMountPoint};</li>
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

    /** What the default listener does with plain HTTP next to the HTTPS one (Chappe {@code InsecureRequests}). */
    static final String INSECURE_REQUESTS_KEY = "vidocq.http.insecure-requests";

    /**
     * {@code true} makes the server's own origin match the scheme of the connection on the native WebSocket routes
     * (the default of Chappe's {@code WebSocketOrigins}), as by default; {@code false} compares host and port only
     * ({@code WebSocketOrigins.hostAndPortOnly()}).
     */
    static final String WEBSOCKET_SAME_SCHEME_KEY = "vidocq.websocket.require-same-scheme";

    /**
     * Internal: the file the default listener writes the port it bound to, once it listens and again after each
     * {@link #resume()}. The test launchers of {@code @VidocqTest} and {@code @VidocqIntegrationTest} set it, to
     * learn the port the system picked for port {@code 0} without depending on the logging configuration of the
     * application.
     */
    static final String PORT_FILE = "vidocq.chappe.listener.default.port-file";

    private final List<Server> servers = new ArrayList<>();
    /** The value of {@link #PORT_FILE}, or {@code null}. */
    private String portFile;
    /** The address each listener bound, by name, read once after its start: a stopped server forgets it. */
    private final Map<String, InetSocketAddress> boundAddresses = new LinkedHashMap<>();
    private ChappeMountPoint mountPoint;
    /** The trusted proxies of the listeners that have some, by listener name. */
    private Map<String, TrustedProxySettings> proxies = Map.of();
    /** What Chappe read of the configuration: the limits every listener's server applies; {@code null} before. */
    private ServerSettings settings;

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
                "vidocq.https.*",
                "vidocq.tls.*",
                INSECURE_REQUESTS_KEY,
                "vidocq.http.max-connections",
                "vidocq.http.max-connections-per-address",
                "vidocq.http.stream-idle-timeout",
                "vidocq.http.h2c",
                "vidocq.http.proxy.*");
    }

    @Override
    public void onStart(ExtensionContext context) {
        this.mountPoint = ChappeMountPoint.instance();
        // Chappe reads and checks its settings before any server starts: a mistake in a key fails the boot with
        // nothing listening.
        var chappeSettings = VidocqChappeSettings.of(context.config());
        ServerSettings read = ServerSettings.read(chappeSettings);
        this.settings = read;
        mountPoint.webSocketOrigins(WebSocketOrigins.read(chappeSettings));
        this.portFile = context.config().getValue(PORT_FILE, String.class).orElse(null);

        // after the extensions' own listeners: a name the configuration shares with one of them fails here
        Map<String, TlsSettings> ownTls = new LinkedHashMap<>();
        for (ListenerSettings listener : read.listeners()) {
            mountPoint.declareListener(ChappeListener.http(listener.name(), listener.host(), listener.port()));
            // A listener of the configuration with key material of its own, vidocq.chappe.listener.<name>.tls.*
            listener.tls().ifPresent(tls -> ownTls.put(listener.name(), tls));
        }
        ListenerSettings https = httpsListener(read);
        mountPoint.freeze();
        UndeclaredListeners.check(mountPoint, context.config(), https != null);
        // Read before any server starts, as the TLS keys.
        this.proxies = proxies(read, https != null);

        for (Runnable h : mountPoint.beforeStartHooks()) {
            runHookSilently(h, "beforeStart");
        }

        Router defaultRouter = null;
        for (ChappeMountPoint.Declaration d : mountPoint.declarations()) {
            Router router = mountPoint.buildRouter(d.listener().name());
            if (ChappeListener.DEFAULT.equals(d.listener().name())) {
                defaultRouter = router;
                startDefault(d, router, read.insecureRequests());
            } else {
                TlsSettings tls = ownTls.get(d.listener().name());
                start(d.listener(), d.options(), withHsts(router, tls), tls);
            }
        }
        if (https != null) {
            // The same router as the default listener: one set of routes, two transports.
            Router router = defaultRouter != null ? defaultRouter : mountPoint.buildRouter(ChappeListener.DEFAULT);
            TlsSettings tls = https.tls().orElseThrow();
            start(new ChappeListener(ChappeListener.HTTPS, https.host(), https.port(), true), ListenerOptions.DEFAULTS,
                    withHsts(router, tls), tls);
        }
    }

    /** Starts the {@value ChappeListener#DEFAULT} listener, or not, as {@code vidocq.http.insecure-requests} says. */
    private void startDefault(ChappeMountPoint.Declaration declaration, Router router, InsecureRequests insecure) {
        switch (insecure) {
            case ENABLED -> start(declaration.listener(), declaration.options(), router, null);
            case REDIRECT -> startRedirecting(declaration, router);
            case DISABLED -> LOG.log(System.Logger.Level.DEBUG, LISTENER + declaration.listener().name()
                    + "' is not started: its mounts are served over HTTPS only (" + INSECURE_REQUESTS_KEY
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
                ServerSettings.redirectToHttps(() -> bound.boundPort(ChappeListener.HTTPS).orElse(-1),
                        forwardedAsHttps), null);
        LOG.log(System.Logger.Level.INFO, LISTENER + declaration.listener().name() + "' redirects every request to"
                + " the '" + ChappeListener.HTTPS + "' listener (" + INSECURE_REQUESTS_KEY + "=redirect)");
    }

    /**
     * The HTTPS listener of the configuration, or {@code null}.
     *
     * @throws IllegalStateException when another listener is named {@value ChappeListener#HTTPS}
     */
    private ListenerSettings httpsListener(ServerSettings read) {
        ListenerSettings https = read.https().orElse(null);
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
    private void start(ChappeListener declared, ListenerOptions options, Handler served, TlsSettings tls) {
        // What it speaks decides its URL: a declaration that asks for TLS without TLS settings is served plain.
        ChappeListener l = declared.tls() == (tls != null) ? declared
                : new ChappeListener(declared.name(), declared.host(), declared.port(), tls != null);
        TrustedProxySettings trusted = proxies.get(declared.name());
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
            mountPoint.recordProxies(l.name(), trusted.description());
        }

        if (fellBack) {
            LOG.log(System.Logger.Level.WARNING, LISTENER + l.name() + "': port " + l.port()
                    + " is taken, listening on port " + bound.getPort() + " instead");
        }
        LOG.log(options.quiet() ? System.Logger.Level.DEBUG : System.Logger.Level.INFO,
                LISTENER + l.name() + "' started on " + ChappeListener.url(bound, l.tls()) + wildcard(bound));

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
     * What the start-up line adds for a listener bound to every address, {@code  (bound to every address,
     * 0.0.0.0:8443)}, where its URL reads {@code localhost}; nothing for another address, which the URL shows
     * (BUG-20261221-42).
     */
    private static String wildcard(InetSocketAddress bound) {
        java.net.InetAddress address = bound.getAddress();
        if (address == null || !address.isAnyLocalAddress()) {
            return "";
        }
        String host = address instanceof java.net.Inet6Address ? "[::]" : address.getHostAddress();
        return " (bound to every address, " + host + ":" + bound.getPort() + ")";
    }

    /**
     * The trusted proxies of each declared listener and of the {@value ChappeListener#HTTPS} one, by listener name:
     * those that trust some. A range that holds every address is allowed, and said at WARNING: any client can
     * then write the scheme, the address and the host the application reads.
     *
     * @throws IllegalArgumentException as Chappe's {@code ServerSettings.proxies}
     */
    private Map<String, TrustedProxySettings> proxies(ServerSettings read, boolean https) {
        List<String> names = new ArrayList<>();
        mountPoint.declarations().forEach(d -> names.add(d.listener().name()));
        if (https) {
            names.add(ChappeListener.HTTPS);
        }
        Map<String, TrustedProxySettings> byName = new LinkedHashMap<>();
        for (String name : names) {
            read.proxies(name).ifPresent(trusted -> {
                byName.put(name, trusted);
                if (trusted.trustsEveryAddress()) {
                    LOG.log(System.Logger.Level.WARNING, LISTENER + name + "' trusts every address as a proxy ("
                            + trusted.ranges() + "): any client can set the scheme, the address and the"
                            + " host its requests are seen with");
                }
            });
        }
        return byName;
    }

    /** {@code router}, adding the HSTS header of {@code tls} when it has one, or {@code router} itself. */
    private static Handler withHsts(Handler router, TlsSettings tls) {
        // HSTS goes over TLS only: a browser ignores it over plain HTTP (RFC 6797 section 7.2).
        return tls == null ? router : tls.withHsts(router);
    }

    /** Records what a started TLS listener speaks and the HSTS header it sends, for the startup report. */
    private void recordTls(ChappeListener listener, TlsSettings tls) {
        if (tls == null) {
            return;
        }
        mountPoint.recordTls(listener.name(), tls.description());
        tls.hstsHeader().ifPresent(header -> mountPoint.recordHsts(listener.name(), header));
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
                               TlsSettings tls, TrustedProxySettings trusted) {
        Server.Builder builder = settings.applyLimits(Server.builder())
                .host(l.host())
                .port(port)
                .handler(router);
        if (trusted != null) {
            // A proxy's address carries every client it forwards: the limit per address is for the others.
            trusted.applyTo(builder);
        }
        if (tls != null) {
            // Chappe negotiates h2 then http/1.1 by ALPN unless told otherwise.
            tls.applyTo(builder);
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

    /** The listeners of the configuration, as Chappe reads them (tests). */
    List<ChappeListener> resolveListeners(VidocqConfig config) {
        ChappeSettings ofConfig = VidocqChappeSettings.of(config);
        return ServerSettings.read(ofConfig).listeners().stream()
                .map(listener -> ChappeListener.http(listener.name(), listener.host(), listener.port())).toList();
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
