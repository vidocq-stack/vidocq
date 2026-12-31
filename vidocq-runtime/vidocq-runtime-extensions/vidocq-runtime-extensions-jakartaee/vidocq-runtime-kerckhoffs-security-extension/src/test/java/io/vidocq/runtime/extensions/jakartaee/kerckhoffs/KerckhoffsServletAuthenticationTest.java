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

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanismHandler;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Kerckhoffs extension takes over the authentication only when the application has a mechanism. */
class KerckhoffsServletAuthenticationTest {

    @SuppressWarnings("ReferenceEquality") // a proxy equals itself only: identity
    private static Bean<?> bean() {
        return (Bean<?>) Proxy.newProxyInstance(Bean.class.getClassLoader(), new Class<?>[] {Bean.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "bean";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** A bean manager that knows {@code beans} for the mechanism type. */
    private static BeanManager beanManager(Set<Bean<?>> beans) {
        return beanManager(Map.of(HttpAuthenticationMechanism.class, beans));
    }

    /**
     * A bean manager that knows the beans of each type; the mechanism is resolved for a request only, so its lookup is
     * never used here.
     */
    private static BeanManager beanManager(Map<Class<?>, Set<Bean<?>>> beansByType) {
        return (BeanManager) Proxy.newProxyInstance(BeanManager.class.getClassLoader(),
                new Class<?>[] {BeanManager.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getBeans" -> beansByType.getOrDefault(args[0], Set.of());
                    case "createInstance" -> Proxy.newProxyInstance(Instance.class.getClassLoader(),
                            new Class<?>[] {Instance.class}, (instance, called, given) -> {
                                throw new UnsupportedOperationException(called.getName());
                            });
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void aHandlerAloneIsEnoughToTakeOverTheAuthentication() {
        var manager = beanManager(Map.of(HttpAuthenticationMechanismHandler.class, Set.of(bean())));

        assertTrue(new KerckhoffsServletAuthentication().requestAuthentication(manager).isPresent());
    }

    @Test
    void withoutABeanManagerTheContainerKeepsTheAuthentication() {
        assertTrue(new KerckhoffsServletAuthentication().requestAuthentication(null).isEmpty());
    }

    @Test
    void withoutAMechanismTheContainerKeepsTheAuthentication() {
        assertTrue(new KerckhoffsServletAuthentication().requestAuthentication(beanManager(Set.of())).isEmpty());
    }

    @Test
    void aMechanismBeanPutsKerckhoffsInChargeOfEveryRequest() {
        var hook = new KerckhoffsServletAuthentication().requestAuthentication(beanManager(Set.of(bean())));

        assertInstanceOf(LentMechanismAuthentication.class, hook.orElseThrow());
    }

    @Test
    void aMechanismBeanAlsoPutsThePolicyOfJakartaAuthorizationInChargeOfTheAccess() {
        var control = new KerckhoffsServletAuthentication().accessControl(beanManager(Set.of(bean())));

        assertInstanceOf(io.vidocq.jakartaee.kerckhoffs.foy.PolicyAccessControl.class, control.orElseThrow());
    }

    @Test
    void withoutAMechanismTheConstraintsKeepDecidingTheAccess() {
        assertTrue(new KerckhoffsServletAuthentication().accessControl(null).isEmpty());
        assertTrue(new KerckhoffsServletAuthentication().accessControl(beanManager(Set.of())).isEmpty());
    }
}
