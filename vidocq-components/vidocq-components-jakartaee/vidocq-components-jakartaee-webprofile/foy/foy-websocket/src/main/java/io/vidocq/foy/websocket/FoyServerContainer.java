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
package io.vidocq.foy.websocket;

import io.vidocq.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.foy.spi.gen.ComponentInstantiator;
import io.vidocq.foy.spi.gen.EndpointDescriptor;
import io.vidocq.foy.spi.gen.MethodCalls;
import io.vidocq.foy.spi.log.WarningLimiter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.Extension;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;

import java.io.IOException;
import java.net.URI;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The WebSocket container of one web application: its endpoints, the handshake that opens them
 * (WEBSOCKET.md section 5.3) and the defaults of its sessions. Endpoints may be added during the
 * deployment and afterwards, since Vaadin may start Atmosphere at its first request.
 *
 * <p>It serves programmatic endpoints (subclasses of {@link Endpoint}) and annotated ones, whose methods are called
 * through the companion Foy's annotation processor generates. The client API comes with lot 3: its entry points
 * throw {@link DeploymentException}.
 */
final class FoyServerContainer implements ServerContainer {

    private static final System.Logger LOG = System.getLogger(FoyServerContainer.class.getName());

    /** The default maximum size of a text or a binary message: 64 KiB. */
    private static final int DEFAULT_MAX_MESSAGE_SIZE = 65_536;


    /** The most characters of a request path or an Origin a log line holds. */
    private static final int LOGGED_LENGTH = 128;

    private static final int SWITCHING_PROTOCOLS = 101;
    private static final int BAD_REQUEST = 400;
    private static final int FORBIDDEN = 403;
    private static final int INTERNAL_SERVER_ERROR = 500;

    private final EndpointRegistry endpoints = new EndpointRegistry();
    /** The classes of the annotated endpoints: one found by the scan and given by code is deployed once. */
    private final Set<Class<?>> annotatedClasses = ConcurrentHashMap.newKeySet();
    private final ServerEndpointConfig.Configurator defaultConfigurator = new DefaultConfigurator();
    private final OriginPolicy origins;
    /** Holds back the WARNING lines of refused origins, which a client can repeat at will. */
    private final WarningLimiter refusalWarnings = new WarningLimiter();
    /** Holds back the WARNING lines of the errors of the annotated endpoints, which a client can repeat at will. */
    private final WarningLimiter endpointWarnings = new WarningLimiter();
    private final ComponentInstantiator instantiator;
    private final AtomicLong sessionIds = new AtomicLong();
    private final Map<ServerEndpointConfig, Set<FoySession>> openSessions = new ConcurrentHashMap<>();
    /** The open sessions authenticated under an HTTP session, by the current id of that HTTP session. */
    private final Map<String, Set<FoySession>> authenticated = new ConcurrentHashMap<>();
    /**
     * The HTTP sessions whose end began, by id, until they read invalid: {@code sessionDestroyed} runs while the HTTP
     * session is still valid, so a watch registering meanwhile checks here ({@link #opened}).
     */
    private final Map<String, HttpSession> ending = new ConcurrentHashMap<>();
    /**
     * How many times each live HTTP session logged out and stayed valid, by its current id: a WebSocket session reads
     * it at its handshake, and its watch, once registered, closes it when it grew since ({@link #opened}), as
     * {@link #ending} does for an end. One entry per HTTP session that logged out, dropped when it ends.
     */
    private final Map<String, Long> logouts = new ConcurrentHashMap<>();
    private volatile long asyncSendTimeout;
    private volatile long maxSessionIdleTimeout;
    /** Whether {@link #maxSessionIdleTimeout} is the container's own, which pings keep live peers within. */
    private volatile boolean keepAlive;
    /** Whether the application set {@link #maxSessionIdleTimeout}: the transport then takes it as its own bound. */
    private volatile boolean idleTimeoutSetByApplication;
    private final SessionLimits limits;
    /** The bytes that wait in the asynchronous send queues of all the sessions (BUG-20261219-48). */
    private final SendBudget sendBudget;
    private volatile int maxTextMessageBufferSize = DEFAULT_MAX_MESSAGE_SIZE;
    private volatile int maxBinaryMessageBufferSize = DEFAULT_MAX_MESSAGE_SIZE;

    /**
     * @param origins      the origin policy of the container default configurator
     * @param instantiator the web application's component factory, {@code null} when there is none
     *                     (endpoint instances then fail with 500)
     */
    FoyServerContainer(OriginPolicy origins, ComponentInstantiator instantiator) {
        this(origins, instantiator, SessionLimits.DEFAULTS);
    }

    /**
     * @param limits the bounds of the sessions: the idle timeout, in milliseconds, until the application sets its
     *               own (a session quiet for half of it is pinged, and one that sent nothing since the ping when it
     *               expires is closed, BUG-20261210-11), and the bounds of the asynchronous sends that wait
     */
    FoyServerContainer(OriginPolicy origins, ComponentInstantiator instantiator, SessionLimits limits) {
        this.origins = origins;
        this.instantiator = instantiator;
        this.limits = limits;
        this.sendBudget = new SendBudget(limits.maxTotalQueuedBytes(), () -> openSessions.values().stream()
                .flatMap(Set::stream)
                .map(FoySession::getAsyncRemote)
                .map(AsyncRemote.class::cast));
        this.maxSessionIdleTimeout = Math.max(0, limits.idleTimeout());
        this.keepAlive = limits.idleTimeout() > 0;
    }

    // ---------------------------------------------------------------- endpoints

    /**
     * Registers an annotated endpoint, during the deployment or later. A class already registered is left as it is
     * (Jakarta WebSocket 2.2 section 6.4).
     *
     * @throws DeploymentException when the class is no annotated endpoint or breaks a rule of one, its configurator cannot be created, an
     *                             encoder or a decoder does not tell its type, or the path is equivalent to one
     *                             already registered
     */
    @Override
    public void addEndpoint(Class<?> endpointClass) throws DeploymentException {
        if (!annotatedClasses.add(endpointClass)) {
            return;
        }
        boolean added = false;
        try {
            AnnotatedEndpointConfig config = annotatedConfig(endpointClass);
            checkCoders(config);
            endpoints.add(config);
            added = true;
        } catch (DeploymentException e) {
            throw new DeploymentException("The endpoint " + endpointClass.getName() + " is refused: "
                    + e.getMessage(), e);
        } finally {
            if (!added) {
                annotatedClasses.remove(endpointClass);
            }
        }
    }

    /** What the annotation of {@code type} says, with one configurator for all the connections. */
    private AnnotatedEndpointConfig annotatedConfig(Class<?> type) throws DeploymentException {
        Optional<AnnotatedEndpoint> generated = companionOf(type);
        AnnotatedEndpoint companion = generated.isPresent() ? generated.get() : readCompanion(type);
        EndpointDescriptor endpoint = companion.endpoint();
        ServerEndpointConfig.Configurator configurator = null;
        if (endpoint.configurator() != null) {
            try {
                configurator = newComponent(endpoint.configurator().asSubclass(ServerEndpointConfig.Configurator.class));
            } catch (ServletException e) {
                throw new DeploymentException(e.getMessage(), e);
            }
        }
        List<Class<? extends Encoder>> encoders = new ArrayList<>();
        endpoint.encoders().forEach(each -> encoders.add(each.asSubclass(Encoder.class)));
        List<Class<? extends Decoder>> decoders = new ArrayList<>();
        endpoint.decoders().forEach(each -> decoders.add(each.asSubclass(Decoder.class)));
        return new AnnotatedEndpointConfig(ServerEndpointConfig.Builder.create(type, endpoint.path())
                .subprotocols(endpoint.subprotocols()).encoders(encoders).decoders(decoders)
                .configurator(configurator).build(), companion);
    }

    private Optional<AnnotatedEndpoint> companionOf(Class<?> type) {
        return instantiator == null ? Optional.empty() : instantiator.annotatedEndpoint(type);
    }

    /** What {@code foy-processor} would have generated for {@code type}, from its class file. */
    private AnnotatedEndpoint readCompanion(Class<?> type) throws DeploymentException {
        if (instantiator == null || !EndpointClassReader.isDeployable(type)) {
            throw new DeploymentException(notAnAnnotatedEndpoint(type));
        }
        EndpointClass read = EndpointClassReader.read(type);
        try {
            return new ReadEndpoint(read.descriptor(), instantiator.methodCalls(type, read.methods()));
        } catch (ServletException e) {
            throw new DeploymentException(e.getMessage(), e);
        }
    }

    /** The companion of an endpoint {@code foy-processor} did not see. */
    private record ReadEndpoint(EndpointDescriptor endpoint, MethodCalls calls) implements AnnotatedEndpoint {
        @Override
        public Object call(int method, Object target, Object[] arguments) throws Throwable {
            return calls.call(method, target, arguments);
        }
    }

    /** Whether {@code type} is an annotated endpoint to deploy, whatever compiled it. */
    boolean isAnnotatedEndpoint(Class<?> type) {
        return companionOf(type).isPresent() || EndpointClassReader.isDeployable(type);
    }

    /** Why {@link #isAnnotatedEndpoint} answers {@code false} for {@code type}, as a message says it. */
    static String notAnAnnotatedEndpoint(Class<?> type) {
        return type.getName() + " is not a public concrete class annotated with @ServerEndpoint";
    }

    /**
     * A class of the application the container creates once, by the component factory of the application.
     *
     * @throws ServletException when the factory cannot create it, or there is none
     */
    <T> T newComponent(Class<T> type) throws ServletException {
        if (instantiator == null) {
            throw new ServletException("no component instantiator in this web application for " + type.getName());
        }
        return instantiator.newInstance(type);
    }

    /**
     * Registers a programmatic endpoint, during the deployment or later.
     *
     * @throws DeploymentException when the class is not an {@link Endpoint}, an encoder or a decoder does not tell
     *                             its type, or the path is invalid or equivalent to one already registered
     */
    @Override
    public void addEndpoint(ServerEndpointConfig config) throws DeploymentException {
        requireEndpoint(config);
        endpoints.add(config);
    }

    /**
     * Runs the handshake of {@code httpServletRequest} for {@code sec}, as the filter does for a
     * registered endpoint.
     *
     * @throws IllegalArgumentException when the request and the response are not HTTP ones
     * @throws DeploymentException      when the class is not an {@link Endpoint}, or the upgrade fails
     */
    @Override
    public void upgradeHttpToWebSocket(Object httpServletRequest, Object httpServletResponse,
                                       ServerEndpointConfig sec, Map<String, String> pathParameters)
            throws IOException, DeploymentException {
        if (!(httpServletRequest instanceof HttpServletRequest request)
                || !(httpServletResponse instanceof HttpServletResponse response)) {
            throw new IllegalArgumentException("upgradeHttpToWebSocket takes an HttpServletRequest and an "
                    + "HttpServletResponse");
        }
        requireEndpoint(sec);
        try {
            handshake(request, response,
                    new EndpointMatch(sec, pathParameters == null ? Map.of() : Map.copyOf(pathParameters)));
        } catch (ServletException e) {
            throw new DeploymentException("The WebSocket upgrade failed", e);
        }
    }

    /** The endpoint of a decoded context-relative path, {@code null} when none matches. */
    EndpointMatch match(String contextRelativePath) {
        return endpoints.match(contextRelativePath);
    }

    /** Checks the endpoint class of {@code config}, and that each of its encoders and decoders tells its type. */
    private static void requireEndpoint(ServerEndpointConfig config) throws DeploymentException {
        if (!Endpoint.class.isAssignableFrom(config.getEndpointClass())) {
            throw new DeploymentException(config.getEndpointClass().getName() + " does not extend "
                    + Endpoint.class.getName() + ": an annotated endpoint is deployed by its class, with the path of its "
                    + "annotation");
        }
        checkCoders(config);
    }

    private static void checkCoders(ServerEndpointConfig config) throws DeploymentException {
        try {
            Coders.check(config);
        } catch (IllegalStateException e) {
            throw new DeploymentException("The endpoint " + config.getPath() + " is refused: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- handshake

    /**
     * Answers the handshake of {@code request} for {@code match} (WEBSOCKET.md section 5.3, steps 4
     * to 7). A refusal sets the status, and the header of a 426, with an empty body: no error page
     * runs. An accepted handshake upgrades the request; the transport writes the 101.
     */
    void handshake(HttpServletRequest request, HttpServletResponse response, EndpointMatch match)
            throws IOException, ServletException {
        Handshake.Refusal refusal = Handshake.validate(request);
        if (refusal != null) {
            response.setStatus(refusal.status());
            if (refusal.header() != null) {
                response.setHeader(refusal.header(), refusal.value());
            }
            return;
        }
        HandshakeRequestImpl handshakeRequest;
        try {
            handshakeRequest = new HandshakeRequestImpl(request);
        } catch (IllegalArgumentException e) {
            // A Host that is not host[:port] (RFC 9112 section 3.2), or a target that is not a URI. The
            // line names the path and the reason, never the query.
            LOG.log(System.Logger.Level.DEBUG, () -> "WebSocket handshake on "
                    + OriginPolicy.printable(request.getRequestURI()) + " refused (400): " + e.getMessage());
            response.setStatus(BAD_REQUEST);
            return;
        }
        // This connection's view of the registered config, with its own user properties.
        var config = new ConnectionConfig(match.config());
        String origin = request.getHeader("Origin");
        HandshakeScope scope = HandshakeScope.of(request, instantiator, origins);
        boolean handedOver = false;
        try {
            handedOver = answer(scope, config, origin, request, response, handshakeRequest, match);
        } finally {
            if (!handedOver) {
                scope.destroyInstances();
            }
        }
    }

    /**
     * Negotiates, then answers.
     *
     * @return whether a session took the connection over, and with it the instances of {@code scope}
     */
    private boolean answer(HandshakeScope scope, ConnectionConfig config, String origin, HttpServletRequest request,
                           HttpServletResponse response, HandshakeRequestImpl handshakeRequest, EndpointMatch match)
            throws IOException, ServletException {
        var handshakeResponse = new HandshakeResponseImpl();
        Accepted accepted;
        try {
            accepted = ScopedValue.where(HandshakeScope.CURRENT, scope)
                    .call(() -> negotiate(scope, config, origin, handshakeRequest, handshakeResponse));
        } catch (InstantiationException e) {
            LOG.log(System.Logger.Level.WARNING, () -> "WebSocket handshake on " + config.getPath()
                    + " failed (500): no instance of " + config.getEndpointClass().getName()
                    + ", or of an encoder or a decoder of it", e);
            response.setStatus(INTERNAL_SERVER_ERROR);
            return false;
        }
        if (accepted == null) {
            // The scheme hint holds only when the container's own check refused: an application's checkOrigin may not.
            refuseOrigin(request, response, origin, origins,
                    checksWithThePolicy(configuratorOf(config)) && scope.refusesOnlyForTheScheme(origin));
            return false;
        }
        handshakeResponse.getHeaders()
                .forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
        response.setStatus(SWITCHING_PROTOCOLS);
        // The upgrade handler owns the session from here on: it is handed over, not closed.
        request.upgrade(FoyUpgradeHandler.class).prepare(new FoySession(this, config, accepted,
                handshakeRequest, match.pathParameters()));
        return true;
    }

    /** Runs a callback of an endpoint with a CDI request context of its own, if there is CDI. */
    void inRequestContext(Runnable callback) {
        if (instantiator == null) {
            callback.run();
        } else {
            instantiator.inRequestContext(callback);
        }
    }

    /** {@code value} cut to {@link #LOGGED_LENGTH} characters, with an ellipsis when it was longer. */
    private static String cut(String value) {
        return value.length() <= LOGGED_LENGTH ? value : value.substring(0, LOGGED_LENGTH) + "...";
    }

    /**
     * A 403 and one WARNING naming the origin and the setting that would allow it, so a page
     * silently falling back to long polling shows in the log (WEBSOCKET.md section 5.3.1). A client can repeat
     * the refusal at will and chooses the request path and the Origin, so the line holds at most
     * {@link #LOGGED_LENGTH} characters of each, and comes once a minute at most (the others go to
     * {@code DEBUG}, with the same cap). When only the scheme decided, it says so and names the setting that
     * turns the scheme check off.
     */
    private void refuseOrigin(HttpServletRequest request, HttpServletResponse response, String origin,
            OriginPolicy policy, boolean forTheScheme) {
        String message = MessageFormat.format("WebSocket handshake on {0} refused (403): origin {1} is not "
                        + "allowed. Foy allows the server origin{2} and the origins listed in {3} "
                        + "(comma-separated, or * for any){4}",
                OriginPolicy.printable(cut(request.getRequestURI())),
                origin == null ? "(none)" : OriginPolicy.printable(cut(origin)),
                policy.requiresSameScheme() ? " on the scheme of the connection" : "", policy.settingName(),
                forTheScheme ? ". The origin is the server host and port on another scheme than the connection "
                        + "(https on TLS); " + policy.schemeSetting() + "=false compares host and port only" : "");
        long heldBack = refusalWarnings.admit("origin-refused");
        if (heldBack < 0) {
            LOG.log(System.Logger.Level.DEBUG, message);
        } else {
            LOG.log(System.Logger.Level.WARNING, heldBack == 0 ? message
                    : message + " (" + heldBack + " more since the previous warning, logged at DEBUG)");
        }
        response.setStatus(FORBIDDEN);
    }

    /**
     * Whether {@code configurator}'s {@code checkOrigin} is the origin policy: the container default, or the API's
     * base configurator, which delegates to it. An application's subclass may decide otherwise.
     */
    private static boolean checksWithThePolicy(ServerEndpointConfig.Configurator configurator) {
        Class<?> type = configurator.getClass();
        return DefaultConfigurator.class.equals(type) || ServerEndpointConfig.Configurator.class.equals(type);
    }

    /** The configurator of {@code config}, the container default when it has none. */
    private ServerEndpointConfig.Configurator configuratorOf(ServerEndpointConfig config) {
        return config.getConfigurator() != null ? config.getConfigurator() : defaultConfigurator;
    }

    /**
     * The configurator calls, in the order of WEBSOCKET.md section 5.3, on the request thread and
     * within the handshake scope: Atmosphere pairs {@code modifyHandshake} and
     * {@code getEndpointInstance} through a {@code ThreadLocal}. {@code modifyHandshake} gets the
     * connection's config, so what it stores in the user properties stays with this connection.
     *
     * @return what they decided, {@code null} when the origin is refused
     * @throws InstantiationException when the endpoint, an encoder or a decoder cannot be created
     */
    private Accepted negotiate(HandshakeScope scope, ConnectionConfig config, String origin,
                               HandshakeRequestImpl request, HandshakeResponseImpl response) throws InstantiationException {
        ServerEndpointConfig.Configurator configurator = configuratorOf(config);
        if (!configurator.checkOrigin(origin)) {
            return null;
        }
        String subprotocol = configurator.getNegotiatedSubprotocol(config.getSubprotocols(),
                request.requestedSubprotocols());
        // Foy installs no extension: whatever the configurator answers, none is negotiated.
        configurator.getNegotiatedExtensions(List.of(), request.requestedExtensions());
        configurator.modifyHandshake(config, request, response);
        Object instance;
        try {
            instance = configurator.getEndpointInstance(config.getEndpointClass());
        } finally {
            if (EndpointOwnership.isOf(configurator)) {
                scope.leaveInstances();
            }
        }
        AnnotatedEndpointConfig annotated = config.registered() instanceof AnnotatedEndpointConfig a ? a : null;
        Class<?> expected = annotated == null ? Endpoint.class : annotated.getEndpointClass();
        if (!expected.isInstance(instance)) {
            throw new InstantiationException("the configurator of " + config.getPath() + " returned "
                    + (instance == null ? "null" : instance.getClass().getName()) + ", not a " + expected.getName());
        }
        Coders coders = Coders.of(config, scope::newInstance);
        Endpoint endpoint = annotated == null ? (Endpoint) instance
                : new AnnotatedEndpointAdapter(annotated, instance, coders, endpointWarnings);
        return new Accepted(subprotocol == null ? "" : subprotocol, endpoint, coders, scope::destroyInstances);
    }

    // ---------------------------------------------------------------- sessions

    String nextSessionId() {
        return Long.toString(sessionIds.incrementAndGet());
    }

    /**
     * {@code session} is open; one whose login an HTTP session holds is also watched for the end of that HTTP
     * session ({@link #httpSessionEnded}). An HTTP session that ended, or began to end, before the watch began ends
     * {@code session} at once.
     *
     * <p>The watch is registered first, then checked against what ended: an end that runs after the registration
     * finds the session in {@link #authenticated}; one that ran before it left its id in {@link #ending} (the HTTP
     * session's {@code sessionDestroyed} runs while it is still valid) or left the HTTP session invalid. A logout that
     * keeps the HTTP session goes the same way: one after the registration finds the session in
     * {@link #authenticated}, one since the handshake left the count of {@link #logouts} higher than the handshake
     * read it (BUG-20261219-49). An id change that ran between the read of the id and the registration moves the
     * watch to the new id.
     */
    void opened(FoySession session) {
        openSessions.compute(session.config(), (config, sessions) -> {
            Set<FoySession> open = sessions == null ? ConcurrentHashMap.newKeySet() : sessions;
            open.add(session);
            return open;
        });
        HttpSession httpSession = session.authenticatingHttpSession();
        if (httpSession == null) {
            return;
        }
        String id = httpSession.getId();
        authenticated.compute(id, (key, sessions) -> {
            Set<FoySession> watched = sessions == null ? ConcurrentHashMap.newKeySet() : sessions;
            watched.add(session);
            session.watchedUnder(key);
            return watched;
        });
        for (String current = httpSession.getId(); !current.equals(id); current = httpSession.getId()) {
            httpSessionIdChanged(id, current);
            id = current;
        }
        forgetEnded();
        if (ending.containsKey(id) || !isValid(httpSession)) {
            unwatch(session);
            session.httpSessionEnded();
        } else if (logouts.getOrDefault(id, 0L) > session.logoutsAtHandshake()) {
            unwatch(session);
            session.loggedOut();
        }
    }

    /**
     * How many times {@code httpSession} logged out and stayed valid so far, {@code 0} for none or no session: read
     * by a WebSocket session when the handshake builds it.
     */
    long logoutsOf(HttpSession httpSession) {
        return httpSession == null ? 0 : logouts.getOrDefault(httpSession.getId(), 0L);
    }

    void closed(FoySession session) {
        openSessions.computeIfPresent(session.config(), (config, sessions) -> {
            sessions.remove(session);
            return sessions.isEmpty() ? null : sessions;
        });
        unwatch(session);
    }

    /**
     * {@code session} no longer follows its HTTP session, if it did. When an id change moved the watch after
     * {@link FoySession#watchedUnder()} was read, the closed session stays under the new id: harmless, as ending a
     * closed session does nothing, and the entry goes when that HTTP session ends.
     */
    private void unwatch(FoySession session) {
        String id = session.watchedUnder();
        if (id != null) {
            authenticated.computeIfPresent(id, (key, sessions) -> {
                sessions.remove(session);
                return sessions.isEmpty() ? null : sessions;
            });
        }
    }

    /**
     * {@code httpSession} is ending (its {@code sessionDestroyed}: invalidated, expired, evicted at the live session
     * limit, or the application undeployed): every WebSocket session whose login it holds loses its principal and
     * closes with 1008 (Jakarta WebSocket 2.2 section 7.2). Its id stays in {@link #ending} until it reads invalid,
     * for a watch that registers meanwhile ({@link #opened}).
     */
    void httpSessionEnded(HttpSession httpSession) {
        String id = httpSession.getId();
        ending.put(id, httpSession);
        logouts.remove(id);
        forgetEnded();
        Set<FoySession> sessions = authenticated.remove(id);
        if (sessions != null) {
            sessions.forEach(FoySession::httpSessionEnded);
        }
    }

    /**
     * {@code httpSession} logged out and stays valid ({@code HttpServletRequest.logout()} without an invalidation):
     * every WebSocket session whose login it held loses its principal and closes with 1008, as when it ends. They no
     * longer follow it, so its later end closes nothing again; a WebSocket opened after a new login is watched anew.
     * The logout is counted first, so that a WebSocket session whose handshake ran before it and whose watch is not
     * registered yet closes when it registers ({@link #opened}).
     */
    void httpSessionLoggedOut(HttpSession httpSession) {
        String id = httpSession.getId();
        logouts.merge(id, 1L, Long::sum);
        Set<FoySession> sessions = authenticated.remove(id);
        if (sessions != null) {
            sessions.forEach(FoySession::loggedOut);
        }
    }

    /**
     * Drops from {@link #ending} the HTTP sessions that now read invalid: a watch that registers from now on sees it
     * itself. What stays is the sessions still running their {@code sessionDestroyed}, and the last ended ones until
     * the next end or watch: a handful of references, no growth.
     */
    private void forgetEnded() {
        ending.values().removeIf(ended -> !isValid(ended));
    }

    /** The HTTP session {@code oldId} is now {@code newId}: the sessions it authenticated, and its logouts, follow it. */
    void httpSessionIdChanged(String oldId, String newId) {
        Long loggedOut = logouts.remove(oldId);
        if (loggedOut != null) {
            logouts.merge(newId, loggedOut, Long::sum);
        }
        Set<FoySession> sessions = authenticated.remove(oldId);
        if (sessions == null) {
            return;
        }
        authenticated.merge(newId, sessions, (current, moved) -> {
            current.addAll(moved);
            return current;
        });
        sessions.forEach(session -> session.watchedUnder(newId));
    }

    /** Whether {@code session} is still valid: an invalidated one throws on {@code getCreationTime}. */
    private static boolean isValid(HttpSession session) {
        try {
            session.getCreationTime();
            return true;
        } catch (IllegalStateException _) {
            return false;
        }
    }

    /** A snapshot of the open sessions of {@code config}. */
    Set<Session> openSessions(ServerEndpointConfig config) {
        return Set.copyOf(openSessions.getOrDefault(config, Set.of()));
    }

    // ---------------------------------------------------------------- WebSocketContainer

    @Override
    public long getDefaultAsyncSendTimeout() {
        return asyncSendTimeout;
    }

    @Override
    public void setAsyncSendTimeout(long timeoutMillis) {
        asyncSendTimeout = timeoutMillis;
    }

    /**
     * The idle timeout of the sessions opened from now on: by default the container's own
     * ({@link SessionLimits#idleTimeout()}), within which pings keep a live peer open.
     */
    @Override
    public long getDefaultMaxSessionIdleTimeout() {
        return maxSessionIdleTimeout;
    }

    /**
     * Replaces the idle timeout of the sessions opened from now on; {@code 0} or less for none. A timeout the
     * application sets is the plain one of the API: no frame in or out for that long closes the session, and the
     * container sends no ping. The transport's own idle bound of those sessions becomes this timeout too
     * (BUG-20261210-52).
     */
    @Override
    public void setDefaultMaxSessionIdleTimeout(long timeout) {
        keepAlive = false;
        idleTimeoutSetByApplication = true;
        maxSessionIdleTimeout = timeout;
    }

    /** Whether the sessions opened now keep their peer alive with pings within the default idle timeout. */
    boolean keepsAlive() {
        return keepAlive;
    }

    /**
     * Whether the application set the idle timeout of the sessions opened now: the transport's idle bound then
     * follows it, where the container's own default leaves the transport its bound.
     */
    boolean idleTimeoutSetByApplication() {
        return idleTimeoutSetByApplication;
    }

    /** The bounds of the sessions. */
    SessionLimits limits() {
        return limits;
    }

    /** The bytes that wait in the asynchronous send queues of all the sessions. */
    SendBudget sendBudget() {
        return sendBudget;
    }

    @Override
    public int getDefaultMaxBinaryMessageBufferSize() {
        return maxBinaryMessageBufferSize;
    }

    @Override
    public void setDefaultMaxBinaryMessageBufferSize(int max) {
        maxBinaryMessageBufferSize = max;
    }

    @Override
    public int getDefaultMaxTextMessageBufferSize() {
        return maxTextMessageBufferSize;
    }

    @Override
    public void setDefaultMaxTextMessageBufferSize(int max) {
        maxTextMessageBufferSize = max;
    }

    /** None: Foy installs no extension ({@code permessage-deflate} is not supported). */
    @Override
    public Set<Extension> getInstalledExtensions() {
        return Set.of();
    }

    @Override
    public Session connectToServer(Object annotatedEndpointInstance, URI path) throws DeploymentException {
        throw clientApiNotSupported();
    }

    @Override
    public Session connectToServer(Class<?> annotatedEndpointClass, URI path) throws DeploymentException {
        throw clientApiNotSupported();
    }

    @Override
    public Session connectToServer(Endpoint endpointInstance, ClientEndpointConfig cec, URI path)
            throws DeploymentException {
        throw clientApiNotSupported();
    }

    @Override
    public Session connectToServer(Class<? extends Endpoint> endpointClass, ClientEndpointConfig cec, URI path)
            throws DeploymentException {
        throw clientApiNotSupported();
    }

    private static DeploymentException clientApiNotSupported() {
        return new DeploymentException("The WebSocket client API is not supported yet (Foy WebSocket lot 3)");
    }
}
