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

import io.vidocq.transport.chappe.api.ForwardingRequest;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketOrigins;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;
import io.vidocq.runtime.extensions.essentials.chappe.spi.ChainableHandler;
import io.vidocq.runtime.extensions.essentials.chappe.spi.MountOrder;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single attachment point shared between extensions to contribute handlers to the Chappe engine.
 * <p>
 * The contributing extensions ({@code vidocq-servlet-chappe-extension},
 * {@code vidocq-rest-chappe-extension}, ...) call
 * {@link #mount(String, String, Handler)} during their {@code onStart} phase.
 * {@link ChappeServerBootstrap} then assembles the {@link Router} and starts a
 * {@link io.vidocq.transport.chappe.api.Server Server} by listener.
 * </p>
 *
 * <p>Thread-safety: all contributions must be made during the phase
 * {@code onStart} (single-threaded orchestrated by {@code VidocqBootstrap}). The instance is
 * then frozen when the server starts.</p>
 *
 * <p>An extension may also bring a listener of its own, with
 * {@link #declareListener(ChappeListener, ListenerOptions)}: {@link ChappeServerBootstrap} starts it with
 * those of the configuration ({@code vidocq.chappe.listeners}).</p>
 */
public final class ChappeMountPoint {

    private static final AtomicReference<ChappeMountPoint> INSTANCE = new AtomicReference<>();

    /** Names the class that declares a listener, for the error when the configuration lists it too. */
    private static final StackWalker CALLER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private static final String LISTENER_NAME = "listenerName";
    private static final String LISTENER = "listener '";
    private static final String PREFIX = "prefix";

    private final Map<String, Router.Builder> routers = new LinkedHashMap<>();
    private WebSocketOrigins webSocketOrigins = WebSocketOrigins.sameOrigin();
    /**
     * The WebSocket endpoints of each listener, added to its router by {@link #buildRouter} with the origin policy in
     * force then: {@link #webSocketOrigins} is set once the extensions registered their endpoints.
     */
    private final Map<String, List<PendingWebSocket>> webSockets = new LinkedHashMap<>();

    private record PendingWebSocket(String pattern, WebSocketHandler handler) {}
    /** Mounts by listener, applied to the router longest prefix first when the server starts. */
    private final Map<String, List<PendingMount>> mounts = new LinkedHashMap<>();
    private final Map<String, Declaration> listeners = new LinkedHashMap<>();
    private final List<Runnable> beforeStartHooks = new ArrayList<>();
    private final List<Runnable> beforeStopHooks = new ArrayList<>();
    private final List<Runnable> afterStopHooks = new ArrayList<>();
    private volatile boolean frozen;
    /** The URL each started listener really listens on, by name: read by report sections and the dev console. */
    private final Map<String, String> boundUrls = new ConcurrentHashMap<>();
    /** What each started TLS listener speaks, by name: read by the startup report. */
    private final Map<String, String> tlsDescriptions = new ConcurrentHashMap<>();
    /** The Strict-Transport-Security header each started TLS listener sends, by name: read by the startup report. */
    private final Map<String, String> hstsHeaders = new ConcurrentHashMap<>();
    /** By listener name, the proxies it trusts and the headers it reads from them. */
    private final Map<String, String> trustedProxies = new ConcurrentHashMap<>();
    /** The port each started listener really listens on, by name. */
    private final Map<String, Integer> boundPorts = new ConcurrentHashMap<>();
    /** The listeners that answer every request with a redirect to the HTTPS listener. */
    private final Set<String> redirecting = ConcurrentHashMap.newKeySet();
    /** The pages extensions advertised, by listener, in the order they were advertised. */
    private final Map<String, List<Page>> pages = new LinkedHashMap<>();
    /** The owners of the mounts of each shared prefix, in their order, by listener: for the startup report. */
    private final Map<String, Map<String, List<String>>> shared = new ConcurrentHashMap<>();

    /** By owner, the path its first mount serves below: the mounts themselves go when the routers are built. */
    private final Map<String, String> servedUnder = new ConcurrentHashMap<>();

    ChappeMountPoint() {}

    /**
     * Accesses the single, non-null instance after starting {@link ChappeEngineExtension}.
     * <p>Access the singleton. Non-null after {@link ChappeEngineExtension} has started.</p>
     */
    public static ChappeMountPoint instance() {
        ChappeMountPoint i = INSTANCE.get();
        if (i == null) {
            throw new IllegalStateException(
                    "ChappeMountPoint not initialized — ChappeEngineExtension must run first");
        }
        return i;
    }

    static void install(ChappeMountPoint mp) {
        INSTANCE.set(mp);
    }

    static void uninstall() {
        INSTANCE.set(null);
    }

    /**
     * A listener and how to start it.
     *
     * @param listener the listener
     * @param options how {@link ChappeServerBootstrap} starts it, {@link ListenerOptions#DEFAULTS} for the
     *        configuration's
     * @param owner the simple name of the class that declared it, {@code null} for a listener of the
     *        configuration
     */
    record Declaration(ChappeListener listener, ListenerOptions options, String owner) {}

    /**
     * Declares a listener of the configuration ({@code vidocq.chappe.listeners}). Called by
     * {@link ChappeServerBootstrap} at startup, after every extension declared its own: a name an extension
     * declared cannot be listed there too. A name the configuration lists twice is declared once, from the
     * same keys.
     *
     * @throws IllegalStateException when an extension declared a listener of that name, or once frozen
     */
    void declareListener(ChappeListener listener) {
        Objects.requireNonNull(listener, "listener");
        ensureOpen();
        Declaration existing = listeners.get(listener.name());
        if (existing != null) {
            if (existing.owner() != null) {
                throw declaredTwice(listener.name(), existing.owner());
            }
            return;
        }
        declare(new Declaration(listener, ListenerOptions.DEFAULTS, null));
    }

    /**
     * Declares a listener of an extension's own, next to the application's: {@link ChappeServerBootstrap}
     * starts one server for it, with {@code options}, and the extension mounts on it by its name, like on any
     * other listener. Callable until the mount point is frozen, from {@code onStart} of an extension that runs
     * after {@link ChappeEngineExtension} (priority 100) and before {@link ChappeServerBootstrap} (10,000).
     *
     * <p>A name has one owner: the listener belongs to the extension, and {@code vidocq.chappe.listeners} must
     * not list it; the boot fails if it does, naming the class that declared it. The listener named
     * {@value ChappeListener#DEFAULT} is the application's.
     *
     * @param listener the listener; its port may be {@code 0}, for a free one
     * @param options how to start it, {@link ListenerOptions#DEFAULTS} to start it like a configured one
     * @throws IllegalArgumentException for the listener named {@value ChappeListener#DEFAULT}
     * @throws IllegalStateException when the name is already declared, or once frozen
     */
    public void declareListener(ChappeListener listener, ListenerOptions options) {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(options, "options");
        ensureOpen();
        if (ChappeListener.DEFAULT.equals(listener.name())) {
            throw new IllegalArgumentException("the listener '" + ChappeListener.DEFAULT
                    + "' is the application's, configured by vidocq.chappe.listener.default.*; declare another name");
        }
        Class<?> caller = CALLER.getCallerClass();
        String owner = caller.getSimpleName().isEmpty() ? caller.getName() : caller.getSimpleName();
        Declaration existing = listeners.get(listener.name());
        if (existing != null) {
            throw existing.owner() == null
                    ? declaredTwice(listener.name(), owner)
                    : new IllegalStateException(LISTENER + listener.name()
                            + "' is already declared by an extension (" + existing.owner() + ")");
        }
        declare(new Declaration(listener, options, owner));
    }

    /**
     * A page a person can open in a browser, on a listener: a user interface or a document an extension serves.
     * @param label what it is, such as {@code Swagger UI}
     * @param path  its path on the listener, starting with {@code /}
     */
    public record Page(String label, String path) {

        public Page {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(path, "path");
            if (!path.startsWith("/")) {
                throw new IllegalArgumentException("a page path starts with '/': " + path);
            }
        }
    }

    /**
     * Advertises a page an extension serves on a listener, such as the Swagger UI at {@code /openapi/ui}, so that
     * the sections of the startup report and the panels of the dev console that describe that listener can offer
     * to open it, without knowing the extension. Callable until the mount point is frozen, like a mount.
     * @param listenerName the listener it is served on, such as {@value ChappeListener#DEFAULT}
     * @param label        what it is, such as {@code Swagger UI}
     * @param path         its path on that listener, starting with {@code /}
     */
    public void advertise(String listenerName, String label, String path) {
        Objects.requireNonNull(listenerName, LISTENER_NAME);
        Page page = new Page(label, path);
        ensureOpen();
        pages.computeIfAbsent(listenerName, n -> new ArrayList<>()).add(page);
    }

    /**
     * The pages advertised on a listener, in the order they were advertised.
     * @param listenerName the listener name
     * @return the pages, an immutable list, empty when none was advertised
     */
    public List<Page> pages(String listenerName) {
        List<Page> advertised = pages.get(listenerName);
        return advertised == null ? List.of() : List.copyOf(advertised);
    }

    /** Records where a listener really listens, once its server is started, with the scheme of its URL. */
    void recordBound(String listenerName, InetSocketAddress bound, boolean tls) {
        boundUrls.put(listenerName, ChappeListener.url(bound, tls));
        boundPorts.put(listenerName, bound.getPort());
    }

    /** Records that a listener serves nothing itself: it redirects every request to the HTTPS listener. */
    void recordRedirecting(String listenerName) {
        redirecting.add(listenerName);
    }

    /** Records what a TLS listener speaks, once its server is started, for the startup report. */
    void recordTls(String listenerName, String description) {
        tlsDescriptions.put(listenerName, description);
    }

    /** Records the proxies a listener trusts and the headers it reads from them, once its server is started. */
    void recordProxies(String listenerName, String description) {
        trustedProxies.put(listenerName, description);
    }

    /**
     * The proxies a started listener trusts to say where a request comes from, and the headers it reads from them:
     * {@code Forwarded from 10.0.0.0/8, ::1} ({@code vidocq.http.proxy.*},
     * {@code vidocq.chappe.listener.<name>.proxy.*}).
     * @param listenerName the listener name
     * @return the description, empty for a listener that is not started or trusts no proxy
     */
    public Optional<String> trustedProxies(String listenerName) {
        return Optional.ofNullable(trustedProxies.get(listenerName));
    }

    /** Records the Strict-Transport-Security header a TLS listener sends, once its server is started. */
    void recordHsts(String listenerName, String header) {
        hstsHeaders.put(listenerName, header);
    }

    /**
     * The {@code Strict-Transport-Security} header a started TLS listener adds to every response that has none
     * ({@code vidocq.https.hsts.*}, {@code vidocq.chappe.listener.<name>.hsts.*}).
     * @param listenerName the listener name
     * @return the value of the header, empty for a listener that is not started or sends none
     */
    public Optional<String> hstsHeader(String listenerName) {
        return Optional.ofNullable(hstsHeaders.get(listenerName));
    }

    /**
     * What a started TLS listener speaks: its protocols, its cipher suites, whether it asks a client for a
     * certificate.
     * @param listenerName the listener name
     * @return the description, empty for a listener that is not started or speaks plain HTTP
     */
    public Optional<String> tlsDescription(String listenerName) {
        return Optional.ofNullable(tlsDescriptions.get(listenerName));
    }

    /** Forgets every address, once the servers are stopped. */
    void clearBound() {
        boundUrls.clear();
        tlsDescriptions.clear();
        hstsHeaders.clear();
        trustedProxies.clear();
        boundPorts.clear();
        redirecting.clear();
    }

    /**
     * The port a listener really listens on: the one it bound when the configured one was {@code 0} or taken.
     * Known once {@link ChappeServerBootstrap} has started the servers, and read again after a resume, which binds
     * another port for a listener configured on port {@code 0}; forgotten when the servers stop. A handler may
     * call it at each request.
     * @param listenerName the listener name, such as {@value ChappeListener#HTTPS}
     * @return the port; empty when no server of that name is listening
     */
    public OptionalInt boundPort(String listenerName) {
        Integer port = boundPorts.get(listenerName);
        return port == null ? OptionalInt.empty() : OptionalInt.of(port);
    }

    /**
     * Whether a listener answers every request with a redirect to the {@value ChappeListener#HTTPS} listener
     * ({@code vidocq.http.insecure-requests=redirect}) instead of serving its mounts.
     * @param listenerName the listener name, such as {@value ChappeListener#DEFAULT}
     */
    public boolean redirectsToHttps(String listenerName) {
        return redirecting.contains(listenerName);
    }

    /**
     * The URL a listener really listens on, as its start line logs it: {@code http://localhost:43127/}, or
     * {@code https://localhost:8443/} for the {@value ChappeListener#HTTPS} listener, with the port
     * it bound when the configured one was {@code 0} or taken. Known once {@link ChappeServerBootstrap} has started
     * the servers, so from any {@code contribute} of the startup report and afterwards; forgotten when they stop.
     * @param listenerName the listener name, such as {@value ChappeListener#DEFAULT}
     * @return the URL, ending with {@code /}; empty when no server of that name is listening
     */
    public Optional<String> boundUrl(String listenerName) {
        return Optional.ofNullable(boundUrls.get(listenerName));
    }

    private void declare(Declaration declaration) {
        listeners.put(declaration.listener().name(), declaration);
        routers.computeIfAbsent(declaration.listener().name(), n -> Router.builder());
    }

    private static IllegalStateException declaredTwice(String name, String owner) {
        return new IllegalStateException(LISTENER + name + "' is declared by an extension (" + owner
                + "); remove it from vidocq.chappe.listeners");
    }

    /**
     * Mounts a handler on the default listener, under the given prefix.
     * <p>Mount a handler on the default listener under the given prefix.</p>
     */
    public void mount(String prefix, Handler handler) {
        mount(ChappeListener.DEFAULT, prefix, handler, true);
    }

    /**
     * Mounts a handler on a named listener (path stripping).
     * <p>Mount a handler on a named listener.</p>
     */
    public void mount(String listenerName, String prefix, Handler handler) {
        mount(listenerName, prefix, handler, true);
    }

    /**
     * Mounts a handler on a named listener, controlling prefix stripping.
     * With {@code stripPrefix=false} the prefix is used for routing only and the handler sees the
     * full path (see {@link Router.Builder#mount(String, Handler, boolean)}).
     */
    public void mount(String listenerName, String prefix, Handler handler, boolean stripPrefix) {
        Objects.requireNonNull(prefix, PREFIX);
        mount(listenerName, prefix, handler, stripPrefix, routingKey(prefix).length());
    }

    /**
     * Mounts with an explicit routing priority: the router tries the mounts of a listener by
     * descending priority, the default one being the length of the prefix (longest prefix first).
     * Used by {@code vidocq.http.mount.<n>.priority}.
     */
    void mount(String listenerName, String prefix, Handler handler, boolean stripPrefix, int priority) {
        mount(listenerName, prefix, handler, stripPrefix, priority, caller());
    }

    /**
     * Mounts on behalf of {@code owner}, the name a duplicate-prefix error gives the mount: the
     * declarative mounts are named by their keys ({@code vidocq.http.mount.<n>}), not by the extension
     * that applies them.
     */
    void mount(String listenerName, String prefix, Handler handler, boolean stripPrefix, int priority,
               String owner) {
        mount(listenerName, prefix, handler, stripPrefix, priority, owner, MountOrder.DEFAULT);
    }

    /**
     * Mounts a handler that may share its prefix with other mounts of the listener (vidocq#802): the
     * mounts of one prefix are asked by ascending {@code order} ({@link MountOrder}), and each passes on
     * a request it does not serve. Only the last of them may be a plain {@link Handler}.
     *
     * @param stripPrefix whether {@code handler} sees the path below the prefix
     * @param order       its rank among the mounts of the same prefix, the lowest asked first
     * @param owner       what the errors and the startup report name the mount by, its configuration keys
     *                    ({@code vidocq.rest}, {@code vidocq.http.mount.<n>})
     * @throws IllegalStateException when another mount of the prefix has the same order, or when a plain
     *                               handler would come before another mount
     */
    public void mountShared(String listenerName, String prefix, ChainableHandler handler, boolean stripPrefix,
                            int order, String owner) {
        Objects.requireNonNull(prefix, PREFIX);
        mount(listenerName, prefix, handler, stripPrefix, routingKey(prefix).length(), owner, order);
    }

    /**
     * Mounts on behalf of {@code owner} at a rank {@code order} among the mounts of the same prefix. The
     * mounts of a prefix are routed at the highest priority any of them has.
     */
    void mount(String listenerName, String prefix, Handler handler, boolean stripPrefix, int priority,
               String owner, int order) {
        Objects.requireNonNull(listenerName, LISTENER_NAME);
        Objects.requireNonNull(prefix, PREFIX);
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(owner, "owner");
        ensureOpen();
        String key = routingKey(prefix);
        List<PendingMount> listenerMounts = mounts.computeIfAbsent(listenerName, n -> new ArrayList<>());
        var added = new PendingMount(key, handler, stripPrefix, priority, owner, order);
        List<PendingMount> sharing = new ArrayList<>();
        for (PendingMount existing : listenerMounts) {
            if (existing.prefix().equals(key)) sharing.add(existing);
        }
        if (!sharing.isEmpty()) {
            sharing.add(added);
            checkShared(listenerName, key, sharing);
        }
        listenerMounts.add(added);
        servedUnder.putIfAbsent(owner, stripPrefix && !key.isEmpty() ? key : "/");
        routers.computeIfAbsent(listenerName, n -> Router.builder());
    }

    /**
     * The mounts of one prefix make a chain only when each one but the last can pass a request on, and
     * when their orders tell them apart.
     */
    private static void checkShared(String listenerName, String key, List<PendingMount> sharing) {
        String where = LISTENER + listenerName + "': prefix '" + (key.isEmpty() ? "/" : key) + "'";
        String move = "move one of them (vidocq.rest.context-path, vidocq.servlet.context-path, "
                + "vidocq.http.mount.<n>.path)";
        sharing.sort(Comparator.comparingInt(PendingMount::order));
        for (int i = 1; i < sharing.size(); i++) {
            PendingMount before = sharing.get(i - 1);
            PendingMount after = sharing.get(i);
            if (before.order() == after.order()) {
                throw new IllegalStateException(where + " is mounted twice, by " + before.owner() + " and by "
                        + after.owner() + ", with the same order " + after.order() + ": give them different orders "
                        + "(vidocq.http.mount.<n>.order, vidocq.rest.order, vidocq.servlet.order), or " + move);
            }
            if (!(before.handler() instanceof ChainableHandler)) {
                throw new IllegalStateException(where + " is mounted by " + before.owner() + " before "
                        + after.owner() + ", and " + before.owner() + " cannot pass on a request it does not "
                        + "serve, so " + after.owner() + " would never be asked: give " + before.owner()
                        + " the highest order, or " + move);
            }
        }
    }

    /** A mount waiting for the server start; {@code prefix} is already a routing key. */
    private record PendingMount(String prefix, Handler handler, boolean stripPrefix, int priority, String owner,
                                int order) {}

    /**
     * The prefix as the router matches it: the root is spelled {@code ""} or {@code "/"}, and a
     * trailing slash never changes the prefix ({@code /api/} serves {@code /api/items}).
     */
    private static String routingKey(String prefix) {
        return prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
    }

    /** The first class outside this one on the stack: the extension that mounted. */
    private static String caller() {
        return CALLER.walk(frames -> frames.map(StackWalker.StackFrame::getDeclaringClass)
                .filter(c -> c != ChappeMountPoint.class)
                .findFirst().map(Class::getName).orElse("?"));
    }

    /** Prefixes of a listener's mounts, in routing order (longest first). */
    List<String> mountPrefixes(String listenerName) {
        return ordered(listenerName).stream().map(PendingMount::prefix).distinct().toList();
    }

    /**
     * The path below which the mount of {@code owner} serves its own paths: its prefix, or the root when its handler
     * sees the full path ({@code strip-prefix=false}). Known for every owner once the extensions have mounted, so from
     * the startup report on, and for as long as the server runs.
     *
     * @param owner what made the mount, its configuration keys: {@code vidocq.rest}, {@code vidocq.http.mount.<n>}
     * @return the path, {@code /} for the root; empty when {@code owner} mounted nothing
     */
    public Optional<String> servedUnder(String owner) {
        return Optional.ofNullable(servedUnder.get(owner));
    }

    /**
     * The prefixes of a started listener that several mounts share, each with the owners of its mounts in
     * the order they are asked; the prefix {@code /} for the root.
     */
    Map<String, List<String>> sharedPrefixes(String listenerName) {
        return shared.getOrDefault(listenerName, Map.of());
    }

    private List<PendingMount> ordered(String listenerName) {
        List<PendingMount> list = new ArrayList<>(mounts.getOrDefault(listenerName, List.of()));
        // Chappe's router takes the first matching mount: the highest priority, by default the longest
        // prefix, must come first. Stable sort.
        list.sort(Comparator.comparingInt(PendingMount::priority).reversed());
        return list;
    }

    /**
     * Registers a WebSocket endpoint (RFC 6455) on a named listener at the given path pattern
     * (e.g. {@code /ws/rooms/{pin}}), added to {@link #router(String)} when it is built, with the configured origins;
     * used by {@code ChappeMountConfigExtension} for declarative {@code type=websocket} mounts.
     */
    public void webSocket(String listenerName, String pattern, WebSocketHandler handler) {
        Objects.requireNonNull(listenerName, LISTENER_NAME);
        Objects.requireNonNull(pattern, "pattern");
        Objects.requireNonNull(handler, "handler");
        ensureOpen();
        routers.computeIfAbsent(listenerName, n -> Router.builder());
        webSockets.computeIfAbsent(listenerName, n -> new ArrayList<>()).add(new PendingWebSocket(pattern, handler));
    }

    /**
     * Direct access to the {@link Router.Builder} of a listener, for detailed contributions
     * (routes by method, groups, filters).
     * <p>Direct access to a listener's {@link Router.Builder} for fine-grained contributions.</p>
     */
    public Router.Builder router(String listenerName) {
        Objects.requireNonNull(listenerName, LISTENER_NAME);
        ensureOpen();
        return routers.computeIfAbsent(listenerName, n -> Router.builder());
    }

    /**
     * Hook executed just before starting each server.
     * <p>Hook executed right before each server starts.</p>
     */
    public void addBeforeStartHook(Runnable hook) {
        Objects.requireNonNull(hook, "hook");
        ensureOpen();
        beforeStartHooks.add(hook);
    }

    /**
     * Hook executed at stop, before any Chappe server stops.
     * <p>Every listener still serves while the hook runs. It is for work that must reach the peers,
     * such as closing a deployment so that its open WebSocket connections get a Close frame. The hooks
     * run in reverse registration order, mirroring the stop order of the extensions that register them.
     * A hook that throws is logged and does not stop the other hooks nor the servers.</p>
     */
    public void addBeforeStopHook(Runnable hook) {
        Objects.requireNonNull(hook, "hook");
        beforeStopHooks.add(hook);
    }

    /**
     * Hook executed just after each server shuts down.
     * <p>Hook executed right after each server stops.</p>
     */
    public void addAfterStopHook(Runnable hook) {
        Objects.requireNonNull(hook, "hook");
        afterStopHooks.add(hook);
    }

    // --- Internal accessors for ChappeServerBootstrap ---

    Collection<ChappeListener> listeners() {
        return listeners.values().stream().map(Declaration::listener).toList();
    }

    /** Every declared listener, in declaration order: the extensions' first, then the configuration's. */
    List<Declaration> declarations() {
        return List.copyOf(listeners.values());
    }

    /** The listeners something is mounted or routed on, and the declared ones, in the order they were first named. */
    List<String> routedListeners() {
        return List.copyOf(routers.keySet());
    }

    /**
     * The origins the native WebSocket routes accept, applied to every router {@link #buildRouter} builds;
     * same-origin only until set.
     */
    void webSocketOrigins(WebSocketOrigins origins) {
        this.webSocketOrigins = Objects.requireNonNull(origins, "origins");
    }

    Router buildRouter(String listenerName) {
        Router.Builder b = routers.computeIfAbsent(listenerName, n -> Router.builder());
        // Applied once: the pending mounts move into the router, those of a shared prefix as one chain,
        // routed where the first of them comes in priority order.
        List<PendingMount> pending = ordered(listenerName);
        mounts.remove(listenerName);
        Map<String, List<PendingMount>> byPrefix = new LinkedHashMap<>();
        for (PendingMount m : pending) {
            byPrefix.computeIfAbsent(m.prefix(), k -> new ArrayList<>()).add(m);
        }
        Map<String, List<String>> chains = new LinkedHashMap<>();
        for (var entry : byPrefix.entrySet()) {
            List<PendingMount> group = entry.getValue();
            if (group.size() == 1) {
                PendingMount m = group.getFirst();
                b.mount(m.prefix(), m.handler(), m.stripPrefix());
                continue;
            }
            group.sort(Comparator.comparingInt(PendingMount::order));
            chains.put(entry.getKey().isEmpty() ? "/" : entry.getKey(),
                    group.stream().map(PendingMount::owner).toList());
            // The chain gets the full path: it strips the prefix for each mount that asked for it.
            b.mount(entry.getKey(), new MountChain(entry.getKey(), group), false);
        }
        if (!chains.isEmpty()) shared.put(listenerName, java.util.Collections.unmodifiableMap(chains));
        for (PendingWebSocket ws : webSockets.getOrDefault(listenerName, List.of())) {
            b.add(WebSocketRoutes.webSocket(ws.pattern(), ws.handler(), webSocketOrigins));
        }
        webSockets.remove(listenerName);
        return b.build();
    }

    /**
     * The mounts of one prefix, asked in their order: each but the last passes on a request it does not
     * serve ({@link ChainableHandler#handleIfServed}), and the last answers what none before it served.
     */
    private static final class MountChain implements Handler {

        private final String prefix;
        private final Handler[] handlers;
        private final boolean[] strip;

        MountChain(String prefix, List<PendingMount> ordered) {
            this.prefix = prefix;
            this.handlers = ordered.stream().map(PendingMount::handler).toArray(Handler[]::new);
            this.strip = new boolean[ordered.size()];
            for (int i = 0; i < strip.length; i++) strip[i] = ordered.get(i).stripPrefix();
        }

        @Override
        public Response handle(Request request) throws Exception {
            int last = handlers.length - 1;
            for (int i = 0; i < last; i++) {
                Response response = ((ChainableHandler) handlers[i]).handleIfServed(seenBy(i, request));
                if (response != null) return response;
            }
            return handlers[last].handle(seenBy(last, request));
        }

        /** The request as the router gives it to a mount of this prefix, stripped of it or not. */
        private Request seenBy(int i, Request request) {
            if (!strip[i] || prefix.isEmpty()) return request;
            String stripped = request.path().substring(prefix.length());
            String below = stripped.isEmpty() ? "/" : stripped;
            return new ForwardingRequest() {
                @Override public Request delegate() { return request; }
                @Override public String path() { return below; }
                @Override public String contextPath() { return prefix; }
                @Override public String pathInfo() { return below; }
            };
        }
    }

    List<Runnable> beforeStartHooks() {
        return List.copyOf(beforeStartHooks);
    }

    List<Runnable> beforeStopHooks() {
        return List.copyOf(beforeStopHooks);
    }

    List<Runnable> afterStopHooks() {
        return List.copyOf(afterStopHooks);
    }

    void freeze() {
        this.frozen = true;
    }

    private void ensureOpen() {
        if (frozen) {
            throw new IllegalStateException(
                    "ChappeMountPoint is frozen — cannot contribute after server start");
        }
    }
}
