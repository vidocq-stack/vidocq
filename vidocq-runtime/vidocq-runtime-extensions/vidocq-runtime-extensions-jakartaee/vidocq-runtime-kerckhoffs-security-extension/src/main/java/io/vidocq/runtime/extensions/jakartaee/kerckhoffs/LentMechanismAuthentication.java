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
package io.vidocq.runtime.extensions.jakartaee.kerckhoffs;

import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;
import io.vidocq.jakartaee.kerckhoffs.foy.MechanismRequestAuthentication;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.security.enterprise.AuthenticationException;
import jakarta.security.enterprise.AuthenticationStatus;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanismHandler;
import jakarta.security.enterprise.authentication.mechanism.http.HttpMessageContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The authentication of a request by the mechanism of the application, lent by the container for that request alone.
 * A handler of the application, which chooses among several mechanisms (Jakarta Security 4.0, section 3.8.3),
 * prevails: it is no {@link HttpAuthenticationMechanism} itself, so it is put in front of the request as one.
 *
 * <p>The bean is resolved through a handle for each authentication of a request, and for each logout, and a
 * {@code @Dependent} one is destroyed when that call returns, however it ends: its {@code @PreDestroy} runs, and so
 * does the destruction of its own dependent beans. A bean of another scope is shared, and left as it is. The bean is
 * resolved inside {@link MechanismRequestAuthentication}, so a bean that cannot be resolved or made fails the call
 * as a failing mechanism does.
 */
final class LentMechanismAuthentication implements RequestAuthentication {

    private static final System.Logger LOG = System.getLogger(LentMechanismAuthentication.class.getName());

    /** Answers the questions on the session, which the built-in mechanisms answer without a mechanism. */
    private static final MechanismRequestAuthentication SESSIONS = new MechanismRequestAuthentication(() -> {
        throw new IllegalStateException("a mechanism is lent for a request only");
    });

    private final Instance<Object> lookup;

    LentMechanismAuthentication(Instance<Object> lookup) {
        this.lookup = Objects.requireNonNull(lookup, "lookup");
    }

    @Override
    public Outcome validateRequest(HttpServletRequest request, HttpServletResponse response, boolean mandatory)
            throws ServletException {
        var lent = new AtomicReference<Instance.Handle<?>>();
        try {
            return new MechanismRequestAuthentication(() -> lend(lent)).validateRequest(request, response, mandatory);
        } finally {
            release(lent.get());
        }
    }

    @Override
    public void cleanSubject(HttpServletRequest request) {
        var lent = new AtomicReference<Instance.Handle<?>>();
        try {
            new MechanismRequestAuthentication(() -> lend(lent)).cleanSubject(request);
        } finally {
            release(lent.get());
        }
    }

    @Override
    public boolean holdsLogin(HttpSession session) {
        return SESSIONS.holdsLogin(session);
    }

    @Override
    public String loginCaller(HttpSession session) {
        return SESSIONS.loginCaller(session);
    }

    /**
     * The mechanism of the application, or its handler put in front as one. The handle that releases it is kept in
     * {@code lent} before the bean is made, so a bean whose creation fails is released too.
     */
    private HttpAuthenticationMechanism lend(AtomicReference<Instance.Handle<?>> lent) {
        Instance<HttpAuthenticationMechanismHandler> handlers = lookup.select(HttpAuthenticationMechanismHandler.class);
        if (handlers.isUnsatisfied()) {
            Instance.Handle<HttpAuthenticationMechanism> handle =
                    lookup.select(HttpAuthenticationMechanism.class).getHandle();
            lent.set(handle);
            return handle.get();
        }
        Instance.Handle<HttpAuthenticationMechanismHandler> handle = handlers.getHandle();
        lent.set(handle);
        return asMechanism(handle.get());
    }

    /**
     * Destroys a {@code @Dependent} bean once its call has returned; a handle's destroy would also end a shared one.
     * A failure to destroy is logged, never thrown: it must not hide the outcome of the call.
     */
    private static void release(Instance.Handle<?> handle) {
        if (handle == null) {
            return;
        }
        try {
            if (handle.getBean().getScope() == Dependent.class) {
                handle.destroy();
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "A dependent authentication mechanism could not be destroyed", e);
        }
    }

    private static HttpAuthenticationMechanism asMechanism(HttpAuthenticationMechanismHandler handler) {
        return new HttpAuthenticationMechanism() {
            @Override
            public AuthenticationStatus validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                        HttpMessageContext context) throws AuthenticationException {
                return handler.validateRequest(request, response, context);
            }

            @Override
            public AuthenticationStatus secureResponse(HttpServletRequest request, HttpServletResponse response,
                                                       HttpMessageContext context) throws AuthenticationException {
                return handler.secureResponse(request, response, context);
            }

            @Override
            public void cleanSubject(HttpServletRequest request, HttpServletResponse response,
                                     HttpMessageContext context) {
                handler.cleanSubject(request, response, context);
            }
        };
    }
}
