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
package io.vidocq.jakartaee.foy.internal.boot;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.control.RequestContextController;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import org.junit.jupiter.api.Test;
import jakarta.inject.Singleton;
import jakarta.servlet.ServletException;

import java.lang.annotation.Annotation;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What {@link CdiComponentFactory} does for a component that ends before the application: a WebSocket endpoint. */
class CdiComponentLifecycleTest {

    /** A bean of the container. */
    public static class Component {
    }

    /** Not a bean. */
    public static class Plain {
    }

    private final List<String> calls = new ArrayList<>();
    private final Component component = new Component();
    private Class<? extends Annotation> scope = Dependent.class;
    private boolean creationFails;
    private boolean hasController = true;
    private boolean alreadyActive;
    private boolean activationFails;
    private final CdiComponentFactory factory =
            new CdiComponentFactory(beanManager(), ComponentFactory.reflective(getClass().getClassLoader()));

    @Test
    void anInstanceIsDestroyedWithWhatCdiCreatedForIt() throws Exception {
        var created = factory.createInstance(Component.class);
        assertSame(component, created.instance());
        assertEquals(List.of(), calls);

        created.destroy();

        assertEquals(List.of("release"), calls);
    }

    /** CDI registers the dependent objects of a {@code @Singleton} in the context of the first caller. */
    @Test
    void anInstanceOfAnotherScopeIsLeftToItsContext() throws Exception {
        scope = Singleton.class;
        factory.createInstance(Component.class).destroy();

        assertEquals(List.of(), calls);
    }

    @Test
    void aFailedCreationDestroysWhatCdiCreatedForIt() {
        creationFails = true;
        assertThrows(ServletException.class, () -> factory.createInstance(Component.class));

        assertEquals(List.of("release"), calls);
    }

    @Test
    void aClassThatIsNoBeanIsCreatedWithoutCdi() throws Exception {
        var created = factory.createInstance(Plain.class);
        created.destroy();

        assertEquals(Plain.class, created.instance().getClass());
        assertEquals(List.of(), calls);
    }

    @Test
    void aCallbackRunsInARequestContext() {
        factory.inRequestContext(() -> calls.add("callback"));
        factory.inRequestContext(() -> calls.add("another"));

        assertEquals(List.of("activate", "callback", "deactivate", "activate", "another", "deactivate"), calls);
    }

    @Test
    void theContextEndsWhenTheCallbackThrows() {
        var failure = new IllegalStateException("callback");
        Runnable callback = () -> {
            throw failure;
        };

        assertSame(failure, assertThrows(IllegalStateException.class, () -> factory.inRequestContext(callback)));
        assertEquals(List.of("activate", "deactivate"), calls);
    }

    @Test
    void aContextAlreadyActiveIsLeftToWhatActivatedIt() {
        alreadyActive = true;
        factory.inRequestContext(() -> calls.add("callback"));

        assertEquals(List.of("activate", "callback"), calls);
    }

    @Test
    void aCallbackRunsWithoutAContextWhenTheContainerHasNone() {
        hasController = false;
        factory.inRequestContext(() -> calls.add("callback"));

        assertEquals(List.of("callback"), calls);
    }

    @Test
    void aCallbackRunsWhenTheContextCannotStart() {
        activationFails = true;
        factory.inRequestContext(() -> calls.add("callback"));

        assertEquals(List.of("activate", "callback"), calls);
    }

    private BeanManager beanManager() {
        Bean<?> componentBean = bean(Component.class);
        Bean<?> controllerBean = bean(RequestContextController.class);
        return proxy(BeanManager.class, (name, args) -> switch (name) {
            case "getBeans" -> args[0] == Component.class ? Set.of(componentBean)
                    : args[0] == RequestContextController.class && hasController ? Set.of(controllerBean) : Set.of();
            case "resolve" -> controllerBean;
            case "createCreationalContext" -> proxy(CreationalContext.class, (call, _) -> {
                calls.add(call);
                return null;
            });
            case "getReference" -> args[1] == Component.class ? created() : controller();
            default -> throw new UnsupportedOperationException(name);
        });
    }

    private Component created() {
        if (creationFails) {
            throw new IllegalStateException("no component");
        }
        return component;
    }

    private RequestContextController controller() {
        return proxy(RequestContextController.class, (call, _) -> {
            calls.add(call);
            if (activationFails) {
                throw new IllegalStateException("no context");
            }
            return "activate".equals(call) ? !alreadyActive : null;
        });
    }

    private Bean<?> bean(Class<?> type) {
        return proxy(Bean.class, (name, args) -> switch (name) {
            case "getBeanClass" -> type;
            case "getScope" -> scope;
            case "hashCode" -> type.hashCode();
            case "equals" -> args[0] instanceof Bean<?> other && other.getBeanClass() == type;
            default -> throw new UnsupportedOperationException(name);
        });
    }

    private interface Calls {
        Object call(String name, Object[] args);
    }

    private static <T> T proxy(Class<T> type, Calls calls) {
        return type.cast(Proxy.newProxyInstance(CdiComponentLifecycleTest.class.getClassLoader(),
                new Class<?>[] {type}, (_, method, args) -> calls.call(method.getName(), args)));
    }
}
