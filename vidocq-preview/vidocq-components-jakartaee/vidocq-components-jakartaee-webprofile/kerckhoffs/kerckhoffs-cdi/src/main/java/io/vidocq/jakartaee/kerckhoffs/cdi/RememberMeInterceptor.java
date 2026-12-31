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
package io.vidocq.jakartaee.kerckhoffs.cdi;

import io.vidocq.jakartaee.kerckhoffs.core.internal.mechanism.RememberMeSupport;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;
import jakarta.security.enterprise.AuthenticationStatus;
import jakarta.security.enterprise.authentication.mechanism.http.HttpMessageContext;
import jakarta.security.enterprise.authentication.mechanism.http.RememberMe;
import jakarta.security.enterprise.identitystore.RememberMeIdentityStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.Serializable;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Puts {@code @RememberMe} (Jakarta Security 4.0, section 3.8.2) around the {@code validateRequest} and
 * {@code cleanSubject} of the mechanism it is bound to. It runs just inside the automatic session
 * ({@link AutoApplySessionInterceptor}): a caller kept in the session is not asked for the cookie.
 *
 * <p>The expressions of the annotation see the mechanism as {@code self} and the context of the call as
 * {@code httpMessageContext}. The {@link RememberMeIdentityStore} is the one of the application; without it the
 * call fails, never silently runs without the remember-me.
 */
@RememberMe
@Interceptor
@Priority(Interceptor.Priority.PLATFORM_BEFORE + 210)
public class RememberMeInterceptor implements Serializable {

    private static final long serialVersionUID = 1L;

    /** The store of the application, lent for each call and destroyed after it when it is {@code @Dependent}. */
    private transient Instance<RememberMeIdentityStore> stores;

    /** The store as a caller supplies it, when there is no {@link #stores}. */
    private transient Supplier<RememberMeIdentityStore> store;

    /** For the container: the store is injected. */
    public RememberMeInterceptor() {
    }

    /**
     * For a runtime that weaves the interceptor as a bean of its own: the store is looked up by the caller, at each
     * use, and released by it.
     *
     * @param store where the store of the application is found
     */
    public RememberMeInterceptor(Supplier<RememberMeIdentityStore> store) {
        this.store = store;
    }

    /**
     * For a runtime that weaves the interceptor as a bean of its own (the Vidocq runtime extension): the store is
     * resolved from {@code stores} for each call, and a {@code @Dependent} one is destroyed after it.
     *
     * @param stores where the store of the application is found
     */
    public RememberMeInterceptor(Instance<RememberMeIdentityStore> stores) {
        this.stores = stores;
    }

    @Inject
    void store(Instance<RememberMeIdentityStore> stores) {
        this.stores = stores;
    }

    private <R, X extends Exception> R withStore(DependentInstances.Call<RememberMeIdentityStore, R, X> call) throws X {
        return stores != null ? DependentInstances.with(stores, call) : call.apply(store.get());
    }

    /** Forgets the token of the caller who logs out, with the store lent for that call. */
    private void forget(HttpServletRequest request, HttpServletResponse response, InvocationContext invocation,
                        HttpMessageContext context) {
        withStore(lent -> {
            RememberMeSupport.cleanSubject(request, response, lent, settings(invocation, context));
            return lent;
        });
    }

    @AroundInvoke
    public Object intercept(InvocationContext invocation) throws Exception {
        Object[] parameters = invocation.getParameters();
        String method = invocation.getMethod().getName();
        if (parameters.length == 3 && parameters[0] instanceof HttpServletRequest request
                && parameters[2] instanceof HttpMessageContext context) {
            // The response may be null for a logout: HttpServletRequest.logout() has none to give (cleanSubject only).
            HttpServletResponse response = parameters[1] instanceof HttpServletResponse sent ? sent : null;
            if ("validateRequest".equals(method) && response != null) {
                return withStore(lent -> RememberMeSupport.validateRequest(request, response, context, lent,
                        () -> settings(invocation, context), () -> (AuthenticationStatus) invocation.proceed()));
            }
            if ("cleanSubject".equals(method)) {
                try {
                    return invocation.proceed();
                } finally {
                    forget(request, response, invocation, context);
                }
            }
        }
        // Any other call of the mechanism goes through untouched.
        return invocation.proceed();
    }

    private static RememberMeSupport.Settings settings(InvocationContext invocation, HttpMessageContext context) {
        RememberMe annotation = invocation.getInterceptorBinding(RememberMe.class);
        return RememberMeSupport.resolve(annotation,
                Map.of("self", invocation.getTarget(), "httpMessageContext", context));
    }
}
