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

import io.vidocq.foy.spi.gen.ComponentInstantiator;
import io.vidocq.foy.spi.log.WarningLimiter;
import jakarta.servlet.ServletException;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.Extension;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What a container does for its sessions whichever side opened them: their defaults, their bounds, the ones that are
 * open, and the connections the application opens itself (WEBSOCKET.md section 10.5). {@link FoyServerContainer} adds
 * the endpoints of a web application.
 */
class FoyWebSocketContainer implements WebSocketContainer {

    /** The default maximum size of a text or a binary message: 64 KiB. */
    private static final int DEFAULT_MAX_MESSAGE_SIZE = 65_536;

    /** Holds back the WARNING lines of the errors of the annotated endpoints, which a peer can repeat at will. */
    private final WarningLimiter endpointWarnings = new WarningLimiter();
    private final ComponentInstantiator instantiator;
    private final AtomicLong sessionIds = new AtomicLong();
    /** The open sessions, by {@link SessionConfig#scope()}. */
    private final Map<Object, Set<FoySession>> openSessions = new ConcurrentHashMap<>();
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
     * @param instantiator the component factory of the application, {@code null} when there is none
     * @param limits       the bounds of the sessions
     */
    FoyWebSocketContainer(ComponentInstantiator instantiator, SessionLimits limits) {
        this.instantiator = instantiator;
        this.limits = limits;
        this.sendBudget = new SendBudget(limits.maxTotalQueuedBytes(), () -> openSessions.values().stream()
                .flatMap(Set::stream)
                .map(FoySession::getAsyncRemote)
                .map(AsyncRemote.class::cast));
        this.maxSessionIdleTimeout = Math.max(0, limits.idleTimeout());
        this.keepAlive = limits.idleTimeout() > 0;
    }

    // ---------------------------------------------------------------- components of the application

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

    /** Runs a callback of an endpoint with a CDI request context of its own, if there is CDI. */
    void inRequestContext(Runnable callback) {
        if (instantiator == null) {
            callback.run();
        } else {
            instantiator.inRequestContext(callback);
        }
    }

    /** Holds back the WARNING lines of the annotated endpoints. */
    WarningLimiter endpointWarnings() {
        return endpointWarnings;
    }

    // ---------------------------------------------------------------- sessions

    String nextSessionId() {
        return Long.toString(sessionIds.incrementAndGet());
    }

    /** {@code session} is open. */
    void opened(FoySession session) {
        openSessions.compute(session.scope(), (scope, sessions) -> {
            Set<FoySession> open = sessions == null ? ConcurrentHashMap.newKeySet() : sessions;
            open.add(session);
            return open;
        });
    }

    /** {@code session} closed. */
    void closed(FoySession session) {
        openSessions.computeIfPresent(session.scope(), (scope, sessions) -> {
            sessions.remove(session);
            return sessions.isEmpty() ? null : sessions;
        });
    }

    /** A snapshot of the open sessions of {@code scope}. */
    Set<Session> openSessions(Object scope) {
        return Set.copyOf(openSessions.getOrDefault(scope, Set.of()));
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
