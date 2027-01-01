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
package io.vidocq.jakartaee.cassini.internal;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ResourceMethod#onInstanceOf(Class, Class)}: the bean class a bean provider names for the class of an object a
 * sub-resource locator returned joins the classes whose annotations bind the route, with each of its superclasses.
 */
class NamedBeanClassRouteTest {

    public interface Api {
        @GET
        @Path("value")
        Object value();
    }

    public static class Base implements Api {
        @Override
        public Object value() {
            return "base";
        }

        public String value(String unrelated) {
            return unrelated;
        }
    }

    /** Overrides with a covariant return: the compiler adds a bridge method of the same name and parameters. */
    public static class Bean extends Base {
        @Override
        public String value() {
            return "bean";
        }
    }

    /** Stands for a container's class that names the bean class and leads to it by no superclass. */
    public static final class Bean_ClientProxy implements Api {
        @Override
        public Object value() {
            return "proxy";
        }
    }

    public static class Unrelated {
        public String other() {
            return "other";
        }
    }

    private static Method apiValue() throws NoSuchMethodException {
        return Api.class.getMethod("value");
    }

    private static ResourceMethod route(Class<?> beanClass, Method javaMethod) {
        return new ResourceMethod(beanClass, javaMethod, "GET", UriTemplate.compile("/value"), Set.of(), Set.of(),
                beanClass, List.of(), 1, false);
    }

    @Test
    void theBeanClassAndItsSuperclassesJoinTheClassesThatBindTheRoute() throws Exception {
        ResourceMethod route = route(Api.class, apiValue());

        ResourceMethod onProxy = route.onInstanceOf(Bean_ClientProxy.class, Bean.class);

        var classes = onProxy.boundAlsoBy().stream().map(ResourceMethod.BindingSite::resourceClass).toList();
        assertTrue(classes.contains(Bean.class), classes::toString);
        assertTrue(classes.contains(Base.class), classes::toString);
        var beanSite = onProxy.boundAlsoBy().stream().filter(s -> s.resourceClass() == Bean.class).findFirst().orElseThrow();
        assertEquals(String.class, beanSite.method().getReturnType(),
                "the method read is the override, not its bridge");
        var baseSite = onProxy.boundAlsoBy().stream().filter(s -> s.resourceClass() == Base.class).findFirst().orElseThrow();
        assertEquals(Base.class, baseSite.method().getDeclaringClass());
        assertEquals(0, baseSite.method().getParameterCount(), "the overload of another signature is not read");
    }

    @Test
    void theRouteTheOneArgumentFormGivesNamesNoBeanClass() throws Exception {
        ResourceMethod route = route(Api.class, apiValue());

        assertEquals(route.onInstanceOf(Bean_ClientProxy.class, null), route.onInstanceOf(Bean_ClientProxy.class));
    }

    @Test
    void aNamedBeanClassWithNoMethodOfTheRouteChangesNothing() throws Exception {
        ResourceMethod route = route(Api.class, apiValue());

        assertSame(route, route.onInstanceOf(Api.class, Unrelated.class));
    }

    @Test
    void aNamedBeanClassThatIsTheRoutesOwnAddsNothingToWhatItAlreadyBinds() throws Exception {
        ResourceMethod route = route(Base.class, Base.class.getMethod("value"));

        assertSame(route, route.onInstanceOf(Base.class, Base.class));
    }

    @Test
    void aRouteWithNoJavaMethodIsLeftAlone() {
        ResourceMethod route = new ResourceMethod(Bean.class, null, "GET", UriTemplate.compile("/value"), Set.of(),
                Set.of(), Bean.class, List.of(), 1, true, null);

        assertSame(route, route.onInstanceOf(Bean_ClientProxy.class, Bean.class));
    }
}
