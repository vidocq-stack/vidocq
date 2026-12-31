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
package io.vidocq.jakartaee.foy.internal.listener;

import jakarta.enterprise.context.control.RequestContextController;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What the CDI request scope listener asks its {@link BeanManager}, once and per request. */
class CdiRequestScopeListenerTest {

    /** The lookups of the bean, whichever way they are made. */
    private int resolutions;
    private final List<Controller> controllers = new ArrayList<>();

    @Test
    void theBeanIsResolvedOnceAndEachRequestHasItsOwnController() {
        Bean<?> bean = proxy(Bean.class, (p, m, a) -> null);
        var listener = new CdiRequestScopeListener(beanManager(Set.of(bean)));
        var first = request();
        var second = request();
        var third = request();

        listener.requestInitialized(first);
        listener.requestInitialized(second);
        listener.requestDestroyed(first);
        listener.requestInitialized(third);
        listener.requestDestroyed(second);
        listener.requestDestroyed(third);

        assertEquals(1, resolutions, "lookups of RequestContextController for 3 requests");
        assertEquals(3, controllers.size(), "one controller per request");
        controllers.forEach(c -> assertEquals("activate deactivate", String.join(" ", c.calls)));
    }

    @Test
    void aBeanManagerWithoutTheControllerLeavesTheRequestWithoutContext() {
        var listener = new CdiRequestScopeListener(beanManager(Set.of()));
        var request = request();

        listener.requestInitialized(request);
        listener.requestDestroyed(request);

        assertEquals(0, controllers.size());
    }

    private static final class Controller implements RequestContextController {

        private final List<String> calls = new ArrayList<>();

        @Override
        public boolean activate() {
            calls.add("activate");
            return true;
        }

        @Override
        public void deactivate() {
            calls.add("deactivate");
        }
    }

    private BeanManager beanManager(Set<Bean<?>> beans) {
        return proxy(BeanManager.class, (p, method, args) -> switch (method.getName()) {
            case "getBeans" -> {
                resolutions++;
                yield beans;
            }
            case "resolve" -> beans.iterator().next();
            case "createCreationalContext" -> proxy(CreationalContext.class, (c, m, a) -> null);
            case "getReference" -> {
                var controller = new Controller();
                controllers.add(controller);
                yield controller;
            }
            case "createInstance" -> {
                resolutions++;
                throw new UnsupportedOperationException("a lookup through Instance");
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    // A stub is equal to itself only: identity is what equals means here.
    @SuppressWarnings("ReferenceEquality")
    private static ServletRequestEvent request() {
        return new ServletRequestEvent(proxy(ServletContext.class, (p, m, a) -> null), proxy(ServletRequest.class, (p, method, args) ->
                switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> null;
                }));
    }

    @SuppressWarnings("ReferenceEquality")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(CdiRequestScopeListenerTest.class.getClassLoader(), new Class<?>[]{type},
                (p, method, args) -> method.getDeclaringClass() == Object.class
                        ? switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(p);
                            case "equals" -> p == args[0];
                            default -> type.getSimpleName();
                        }
                        : handler.invoke(p, method, args)));
    }
}
