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
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.security.enterprise.AuthenticationStatus;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanismHandler;
import jakarta.security.enterprise.authentication.mechanism.http.HttpMessageContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A {@code @Dependent} mechanism or handler of the application is made for one request, and destroyed after it; a
 * shared one is made once and left alone.
 */
class DependentMechanismTest {

    private static final int REQUESTS = 5;

    /** Counts the creations, the destructions and the requests served of one kind of bean of this test. */
    static final class Counts {
        final AtomicInteger created = new AtomicInteger();
        final AtomicInteger destroyed = new AtomicInteger();
        final AtomicInteger served = new AtomicInteger();

        void reset() {
            created.set(0);
            destroyed.set(0);
            served.set(0);
        }

        int alive() {
            return created.get() - destroyed.get();
        }
    }

    static final Counts MECHANISM = new Counts();
    static final Counts OTHER_MECHANISM = new Counts();
    static final Counts HANDLER = new Counts();
    static final Counts SHARED = new Counts();

    private static void resetAll() {
        for (Counts counts : new Counts[] {MECHANISM, OTHER_MECHANISM, HANDLER, SHARED}) counts.reset();
    }

    /** A dependent mechanism that counts in {@code counts}; it fails for a request whose method is {@code FAIL}. */
    abstract static class CountingMechanism implements HttpAuthenticationMechanism {
        private final Counts counts;

        CountingMechanism(Counts counts) {
            this.counts = counts;
        }

        @PostConstruct
        void init() {
            counts.created.incrementAndGet();
        }

        @PreDestroy
        void destroy() {
            counts.destroyed.incrementAndGet();
        }

        @Override
        public AuthenticationStatus validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                    HttpMessageContext context) {
            counts.served.incrementAndGet();
            if ("FAIL".equals(request.getMethod())) {
                throw new IllegalStateException("the mechanism is broken");
            }
            return AuthenticationStatus.NOT_DONE;
        }
    }

    /** A dependent mechanism of the application. */
    @Dependent
    public static class DependentMechanism extends CountingMechanism {
        public DependentMechanism() {
            super(MECHANISM);
        }
    }

    /** Another dependent mechanism of the application. */
    @Dependent
    public static class OtherMechanism extends CountingMechanism {
        public OtherMechanism() {
            super(OTHER_MECHANISM);
        }
    }

    /** A shared mechanism of the application. */
    @ApplicationScoped
    public static class SharedMechanism extends CountingMechanism {
        public SharedMechanism() {
            super(SHARED);
        }
    }

    /** A dependent mechanism of the application that cannot be made. */
    @Dependent
    public static class UnmadeMechanism implements HttpAuthenticationMechanism {
        @PostConstruct
        void init() {
            throw new IllegalStateException("the mechanism cannot be made");
        }

        @Override
        public AuthenticationStatus validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                    HttpMessageContext context) {
            return AuthenticationStatus.NOT_DONE;
        }
    }

    /** A dependent handler of the application, which chooses the mechanism. */
    @Dependent
    public static class DependentHandler implements HttpAuthenticationMechanismHandler {
        @PostConstruct
        void init() {
            HANDLER.created.incrementAndGet();
        }

        @PreDestroy
        void destroy() {
            HANDLER.destroyed.incrementAndGet();
        }

        @Override
        public AuthenticationStatus validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                    HttpMessageContext context) {
            HANDLER.served.incrementAndGet();
            return AuthenticationStatus.NOT_DONE;
        }
    }

    private static VaubanContainer start(Class<?>... beans) {
        var builder = VaubanContainer.builder();
        for (Class<?> bean : beans) builder.addBeanClass(bean);
        return builder.build();
    }

    private static RequestAuthentication authentication(VaubanContainer container) {
        return new KerckhoffsServletAuthentication().requestAuthentication(container.getBeanManager()).orElseThrow();
    }

    /** A request that answers its {@code method}, and the default value of every other call. */
    private static HttpServletRequest request(String method) {
        return (HttpServletRequest) Proxy.newProxyInstance(DependentMechanismTest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, called, args) -> switch (called.getName()) {
                    case "getMethod" -> method;
                    default -> called.getReturnType() == boolean.class ? Boolean.FALSE : null;
                });
    }

    private static HttpServletResponse response() {
        return (HttpServletResponse) Proxy.newProxyInstance(DependentMechanismTest.class.getClassLoader(),
                new Class<?>[] {HttpServletResponse.class},
                (proxy, called, args) -> called.getReturnType() == boolean.class ? Boolean.FALSE : null);
    }

    @Test
    void aDependentMechanismIsDestroyedAfterEachRequest() throws Exception {
        resetAll();
        try (var container = start(DependentMechanism.class)) {
            var authentication = authentication(container);
            for (int i = 0; i < REQUESTS; i++) {
                assertInstanceOf(RequestAuthentication.Outcome.Anonymous.class,
                        authentication.validateRequest(request("GET"), response(), false));
            }

            assertEquals(REQUESTS, MECHANISM.served.get());
            assertEquals(REQUESTS, MECHANISM.created.get(), "one mechanism per request");
            assertEquals(0, MECHANISM.alive(), "every mechanism made for a request is destroyed after it");
        }
    }

    @Test
    void aDependentMechanismIsDestroyedAfterTheCallerIsForgotten() {
        resetAll();
        try (var container = start(DependentMechanism.class)) {
            var authentication = authentication(container);
            for (int i = 0; i < REQUESTS; i++) {
                authentication.cleanSubject(request("GET"));
            }

            assertEquals(REQUESTS, MECHANISM.created.get());
            assertEquals(0, MECHANISM.alive(), "every mechanism made for a logout is destroyed after it");
        }
    }

    @Test
    void aDependentMechanismThatFailsIsDestroyedToo() {
        resetAll();
        try (var container = start(DependentMechanism.class)) {
            var authentication = authentication(container);
            var request = request("FAIL");
            var response = response();

            assertThrows(ServletException.class, () -> authentication.validateRequest(request, response, true));
            assertEquals(1, MECHANISM.created.get());
            assertEquals(0, MECHANISM.alive(), "the failure still releases the mechanism");
        }
    }

    @Test
    void aMechanismThatCannotBeMadeFailsTheAuthenticationAsAnyFailingMechanism() {
        resetAll();
        try (var container = start(UnmadeMechanism.class)) {
            var authentication = authentication(container);
            var request = request("GET");
            var response = response();

            assertThrows(ServletException.class, () -> authentication.validateRequest(request, response, true));
            assertThrows(IllegalStateException.class, () -> authentication.cleanSubject(request));
        }
    }

    @Test
    void severalMechanismsWithoutAHandlerFailTheAuthentication() {
        resetAll();
        try (var container = start(DependentMechanism.class, OtherMechanism.class)) {
            var authentication = authentication(container);
            var request = request("GET");
            var response = response();

            assertThrows(ServletException.class, () -> authentication.validateRequest(request, response, true));
            assertThrows(IllegalStateException.class, () -> authentication.cleanSubject(request));
            assertEquals(0, MECHANISM.alive() + OTHER_MECHANISM.alive());
        }
    }

    @Test
    void theHandlerOfTheApplicationServesTheRequestsWhenThereAreSeveralMechanisms() throws Exception {
        resetAll();
        try (var container = start(DependentHandler.class, DependentMechanism.class, OtherMechanism.class)) {
            var authentication = authentication(container);
            for (int i = 0; i < REQUESTS; i++) {
                authentication.validateRequest(request("GET"), response(), false);
            }

            assertEquals(REQUESTS, HANDLER.served.get(), "the handler serves every request");
            assertEquals(0, MECHANISM.served.get() + OTHER_MECHANISM.served.get(), "no mechanism is asked directly");
            assertEquals(REQUESTS, HANDLER.created.get(), "one handler per request");
            assertEquals(0, HANDLER.alive(), "every handler made for a request is destroyed after it");
        }
    }

    @Test
    void theQuestionsOnTheSessionNeedNoMechanism() {
        resetAll();
        try (var container = start(DependentMechanism.class)) {
            var authentication = authentication(container);
            var session = (HttpSession) Proxy.newProxyInstance(DependentMechanismTest.class.getClassLoader(),
                    new Class<?>[] {HttpSession.class}, (proxy, called, args) -> null);

            assertFalse(authentication.holdsLogin(session));
            assertNull(authentication.loginCaller(session));
            assertEquals(0, MECHANISM.created.get(), "no mechanism is made outside a request");
        }
    }

    @Test
    void aSharedMechanismIsMadeOnceAndKept() throws Exception {
        resetAll();
        try (var container = start(SharedMechanism.class)) {
            var authentication = authentication(container);
            for (int i = 0; i < REQUESTS; i++) {
                authentication.validateRequest(request("GET"), response(), false);
            }

            assertEquals(REQUESTS, SHARED.served.get());
            assertEquals(1, SHARED.created.get(), "an application-scoped mechanism is shared");
            assertEquals(0, SHARED.destroyed.get(), "a shared mechanism is not destroyed after a request");
        }
    }
}
