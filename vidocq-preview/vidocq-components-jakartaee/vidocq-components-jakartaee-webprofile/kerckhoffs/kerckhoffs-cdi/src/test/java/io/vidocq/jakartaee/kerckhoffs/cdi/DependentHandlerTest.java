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

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.security.enterprise.AuthenticationException;
import jakarta.security.enterprise.AuthenticationStatus;
import jakarta.security.enterprise.authentication.mechanism.http.AuthenticationParameters;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpMessageContext;
import jakarta.security.enterprise.credential.UsernamePasswordCredential;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An identity store handler of the application that is {@code @Dependent} is made for one authentication of a
 * built-in mechanism, and destroyed after it.
 */
class DependentHandlerTest {

    private static VaubanContainer start(Class<?>... beans) {
        var builder = VaubanContainer.builder().addBeanClass(KerckhoffsExtension.class)
                .addBeanClass(IdentityStoreStartCheck.class).addBeanClass(CountingHandler.class);
        for (Class<?> bean : beans) builder.addBeanClass(bean);
        return builder.build();
    }

    private static <T> T proxy(Class<T> type, Function<String, Object> answer) {
        return type.cast(Proxy.newProxyInstance(DependentHandlerTest.class.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> answer.apply(method.getName())));
    }

    private static HttpServletRequest basic(String user) {
        String token = Base64.getEncoder().encodeToString((user + ":x").getBytes(StandardCharsets.UTF_8));
        return proxy(HttpServletRequest.class, method -> "getHeader".equals(method) ? "Basic " + token : null);
    }

    private static HttpMessageContext context(String caller) {
        return proxy(HttpMessageContext.class, method -> switch (method) {
            case "notifyContainerAboutLogin" -> AuthenticationStatus.SUCCESS;
            case "responseUnauthorized" -> AuthenticationStatus.SEND_FAILURE;
            case "isProtected", "isAuthenticationRequest" -> true;
            case "getAuthParameters" -> AuthenticationParameters.withParams()
                    .credential(new UsernamePasswordCredential(caller, "x"));
            default -> null;
        });
    }

    private static AuthenticationStatus authenticate(VaubanContainer container, String user)
            throws AuthenticationException {
        return container.select(HttpAuthenticationMechanism.class).validateRequest(basic(user),
                proxy(HttpServletResponse.class, method -> null), context(user));
    }

    @Test
    void aDependentHandlerIsDestroyedAfterEachBasicAuthentication() throws AuthenticationException {
        CountingHandler.reset();
        try (var container = start(BasicApplication.class)) {
            for (int i = 0; i < 5; i++) {
                assertEquals(AuthenticationStatus.SUCCESS, authenticate(container, "counted"));
                assertEquals(AuthenticationStatus.SEND_FAILURE, authenticate(container, "nobody"));
            }

            assertEquals(10, CountingHandler.CREATED.get(), "one handler per authentication");
            assertEquals(0, CountingHandler.alive(), "every handler made for an authentication is destroyed after it");
        }
    }

    @Test
    void aDependentHandlerIsDestroyedAfterEachFormAuthentication() throws AuthenticationException {
        CountingHandler.reset();
        try (var container = start(CustomFormApplication.class)) {
            for (int i = 0; i < 5; i++) {
                assertEquals(AuthenticationStatus.SEND_FAILURE, authenticate(container, "nobody"));
            }

            assertEquals(5, CountingHandler.CREATED.get(), "one handler per authentication");
            assertEquals(0, CountingHandler.alive(), "every handler made for an authentication is destroyed after it");
        }
    }

    @Test
    void aDependentHandlerThatFailsIsDestroyedToo() {
        CountingHandler.reset();
        try (var container = start(BasicApplication.class)) {
            var mechanism = container.select(HttpAuthenticationMechanism.class);
            var request = basic("broken");
            var response = proxy(HttpServletResponse.class, method -> null);
            var context = context("broken");

            assertThrows(IllegalStateException.class, () -> mechanism.validateRequest(request, response, context));
            assertEquals(1, CountingHandler.CREATED.get());
            assertEquals(0, CountingHandler.alive(), "the failure still releases the handler");
        }
    }
}
