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
package io.vidocq.jakartaee.foy.websocket;

import io.vidocq.jakartaee.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
import io.vidocq.jakartaee.foy.spi.gen.EndpointDescriptor;
import io.vidocq.jakartaee.foy.spi.log.WarningLimiter;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

import java.io.IOException;
import java.text.MessageFormat;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The WebSocket container of one web application: what {@link FoyWebSocketContainer} does, its server endpoints and
 * the handshake that opens them (WEBSOCKET.md section 5.3). Endpoints may be added during the
 * deployment and afterwards, since Vaadin may start Atmosphere at its first request.
 *
 * <p>It serves programmatic endpoints (subclasses of {@link Endpoint}) and annotated ones, whose methods are called
 * through the companion Foy's annotation processor generates.
 */
final class FoyServerContainer extends FoyWebSocketContainer implements ServerContainer {

    private static final System.Logger LOG = System.getLogger(FoyServerContainer.class.getName());

    /** The most characters of a request path or an Origin a log line holds. */
    private static final int LOGGED_LENGTH = 128;

    private static final int SWITCHING_PROTOCOLS = 101;
    private static final int BAD_REQUEST = 400;
    private static final int FORBIDDEN = 403;
    private static final int INTERNAL_SERVER_ERROR = 500;

    private final EndpointRegistry endpoints = new EndpointRegistry();
    /** The classes of the annotated endpoints: one found by the scan and given by code is deployed once. */
    private final Set<Class<?>> annotatedClasses = ConcurrentHashMap.newKeySet();
    /** The companions of the annotated endpoints given by a configuration, which may come at each request. */
    private final Map<Class<?>, AnnotatedEndpoint> companions = new ConcurrentHashMap<>();
    /** Whether the application still starts: an endpoint refused meanwhile ends all of them. */
    private volatile boolean deploying = true;
    /** Why no endpoint is served, {@code null} when they are. */
    private final AtomicReference<DeploymentException> refused = new AtomicReference<>();
    private final ServerEndpointConfig.Configurator defaultConfigurator = new DefaultConfigurator();
    private final OriginPolicy origins;
    /** Holds back the WARNING lines of refused origins, which a client can repeat at will. */
    private final WarningLimiter refusalWarnings = new WarningLimiter();
    private final ComponentInstantiator instantiator;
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

    /**
     * @param origins      the origin policy of the container default configurator
     * @param instantiator the web application's component factory, {@code null} when there is none
     *                     (endpoint instances then fail with 500)
     */
    FoyServerContainer(OriginPolicy origins, ComponentInstantiator instantiator) {
        this(origins, instantiator, SessionLimits.DEFAULTS);
    }

    /** A container without a connector: it opens no connection itself. */
    FoyServerContainer(OriginPolicy origins, ComponentInstantiator instantiator, SessionLimits limits) {
        this(origins, instantiator, limits, null);
    }

    /**
     * @param limits the bounds of the sessions: the idle timeout, in milliseconds, until the application sets its
     *               own (a session quiet for half of it is pinged, and one that sent nothing since the ping when it
     *               expires is closed, BUG-20261210-11), and the bounds of the asynchronous sends that wait
     * @param connector opens the connections of {@code connectToServer}, {@code null} when there is none
     */
    FoyServerContainer(OriginPolicy origins, ComponentInstantiator instantiator, SessionLimits limits,
                       WebSocketConnector connector) {
        super(instantiator, limits, connector);
        this.origins = origins;
        this.instantiator = instantiator;
    }

    // ---------------------------------------------------------------- endpoints

    /**
     * Registers an annotated endpoint, during the deployment or later. A class already registered is left as it is
     * (Jakarta WebSocket 2.2 section 6.4). Refused while the application starts, it ends the other endpoints too
     * ({@link #refuse}).
     *
     * @throws DeploymentException when the class is no annotated endpoint or breaks a rule of one, its configurator cannot be created, an
     *                             encoder or a decoder does not tell its type, or the path is equivalent to one
     *                             already registered
     */
    @Override
    public void addEndpoint(Class<?> endpointClass) throws DeploymentException {
        requireServed();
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
            throw refuse(new DeploymentException("The endpoint " + endpointClass.getName() + " is refused: "
                    + e.getMessage(), e));
        } finally {
            if (!added) {
                annotatedClasses.remove(endpointClass);
            }
        }
    }

    /** What the annotation of {@code type} says, with one configurator for all the connections. */
    private AnnotatedEndpointConfig annotatedConfig(Class<?> type) throws DeploymentException {
        AnnotatedEndpoint companion = companion(type, ServerEndpoint.class);
        EndpointDescriptor endpoint = companion.endpoint();
        return new AnnotatedEndpointConfig(ServerEndpointConfig.Builder.create(type, endpoint.path())
                .subprotocols(endpoint.subprotocols()).encoders(encoders(endpoint)).decoders(decoders(endpoint))
                .configurator(configurator(endpoint, ServerEndpointConfig.Configurator.class)).build(), companion);
    }

    /** Whether {@code type} is an annotated endpoint to deploy, whatever compiled it. */
    boolean isAnnotatedEndpoint(Class<?> type) {
        return companionOf(type, ServerEndpoint.class).isPresent()
                || EndpointClassReader.isDeployable(type, ServerEndpoint.class);
    }

    /** Why {@link #isAnnotatedEndpoint} answers {@code false} for {@code type}, as a message says it. */
    static String notAnAnnotatedEndpoint(Class<?> type) {
        return notAnnotated(type, ServerEndpoint.class);
    }

    /**
     * Registers the endpoint of {@code config}, during the deployment or later: a subclass of {@link Endpoint} or an
     * annotated class, whose annotation then gives neither the path nor the coders. Refused while the application
     * starts, it ends the other endpoints too ({@link #refuse}).
     *
     * @throws DeploymentException when the class is not an endpoint, an encoder or a decoder does not tell
     *                             its type, or the path is invalid or equivalent to one already registered
     */
    @Override
    public void addEndpoint(ServerEndpointConfig config) throws DeploymentException {
        requireServed();
        try {
            endpoints.add(endpointOf(config));
        } catch (DeploymentException e) {
            throw refuse(e);
        }
    }

    /** The application started: an endpoint refused from now on leaves the others alone. */
    void deployed() {
        deploying = false;
    }

    /**
     * An endpoint refused while the application starts ends the ones already deployed, and none is deployed after it
     * (Jakarta WebSocket 2.2 section 5.2.1). The application may keep {@code refusal} to itself, so the log says it.
     *
     * @return {@code refusal}
     */
    private DeploymentException refuse(DeploymentException refusal) {
        if (deploying) {
            refused.set(refusal);
            endpoints.clear();
            LOG.log(System.Logger.Level.WARNING, () -> "No WebSocket endpoint of the application is served, since one "
                    + "was refused while it started: " + refusal.getMessage());
        }
        return refusal;
    }

    private void requireServed() throws DeploymentException {
        DeploymentException cause = refused.get();
        if (cause != null) {
            throw new DeploymentException("No WebSocket endpoint is deployed after one was refused while the "
                    + "application started: " + cause.getMessage(), cause);
        }
    }

    /**
     * Runs the handshake of {@code httpServletRequest} for {@code sec}, as the filter does for a
     * registered endpoint.
     *
     * @throws IllegalArgumentException when the request and the response are not HTTP ones
     * @throws DeploymentException      when the class is not an endpoint, or the upgrade fails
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
        ServerEndpointConfig endpoint = endpointOf(sec);
        try {
            handshake(request, response,
                    new EndpointMatch(endpoint, pathParameters == null ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(pathParameters))));
        } catch (ServletException e) {
            throw new DeploymentException("The WebSocket upgrade failed", e);
        }
    }

    /** The endpoint of a decoded context-relative path, {@code null} when none matches. */
    EndpointMatch match(String contextRelativePath) {
        return endpoints.match(contextRelativePath);
    }

    /**
     * {@code config}, with the companion of its class when it is annotated.
     *
     * @throws DeploymentException when the class is neither a subclass of {@link Endpoint} nor an annotated endpoint,
     *                             or one of the encoders and decoders does not tell its type
     */
    private ServerEndpointConfig endpointOf(ServerEndpointConfig config) throws DeploymentException {
        checkCoders(config);
        Class<?> type = config.getEndpointClass();
        if (Endpoint.class.isAssignableFrom(type)) {
            return config;
        }
        AnnotatedEndpoint known = companions.get(type);
        return new AnnotatedEndpointConfig(config, known != null ? known : newCompanion(type));
    }

    private AnnotatedEndpoint newCompanion(Class<?> type) throws DeploymentException {
        AnnotatedEndpoint companion = companion(type, ServerEndpoint.class);
        companions.put(type, companion);
        return companion;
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
            handshakeRequest = new HandshakeRequestImpl(request, match.pathParameters());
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
                scope.instances().destroy();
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
                opening(handshakeRequest, match.pathParameters())));
        return true;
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
        // The extensions of the endpoint are the installed ones for the configurator. Foy itself has none: whatever
        // the configurator answers, none is negotiated on the connection.
        configurator.getNegotiatedExtensions(config.getExtensions(), request.requestedExtensions());
        configurator.modifyHandshake(config, request, response);
        Object instance;
        try {
            instance = configurator.getEndpointInstance(config.getEndpointClass());
        } finally {
            if (EndpointOwnership.isOf(configurator)) {
                scope.instances().leave();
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
                : new AnnotatedEndpointAdapter(annotated.companion(), annotated.getEndpointClass().getName(), instance,
                        coders, endpointWarnings());
        return new Accepted(subprotocol == null ? "" : subprotocol, endpoint, coders, scope.instances()::destroy);
    }

    // ---------------------------------------------------------------- sessions

    /** What a session keeps of its handshake, read while the handshake runs. */
    OpeningRequest opening(HandshakeRequestImpl request, Map<String, String> pathParameters) {
        HttpSession login = request.authenticatingHttpSession();
        return new OpeningRequest(request.getRequestURI(), request.getQueryString(), request.queryParameters(),
                pathParameters, request.getUserPrincipal(), login, logoutsOf(login), request.localAddress());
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
    @Override
    void opened(FoySession session) {
        super.opened(session);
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

    @Override
    void closed(FoySession session) {
        super.closed(session);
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
}
