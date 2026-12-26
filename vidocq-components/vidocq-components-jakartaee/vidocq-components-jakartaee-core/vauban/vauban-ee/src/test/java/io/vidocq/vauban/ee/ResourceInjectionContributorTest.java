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
package io.vidocq.vauban.ee;

import jakarta.annotation.Resource;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.spi.InitialContextFactory;
import java.lang.reflect.Proxy;
import java.util.Hashtable;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code @Resource} resolution rules of {@link ResourceInjectionContributor}: lookup,
 * then name (with the {@code java:comp/env/} fallback), then the member type against the
 * well-known platform names. JNDI is faked by a map-backed initial context factory.
 */
class ResourceInjectionContributorTest {

    /** A map-backed initial context factory, installed through the JDK system property. */
    public static class MapInitialContextFactory implements InitialContextFactory {
        static final Map<String, Object> BINDINGS = new ConcurrentHashMap<>();
        static final java.util.List<String> LOOKUPS = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public Context getInitialContext(Hashtable<?, ?> environment) {
            return (Context) Proxy.newProxyInstance(MapInitialContextFactory.class.getClassLoader(),
                    new Class<?>[] {Context.class}, (proxy, method, args) -> {
                        if (method.getName().equals("lookup") && args != null && args.length == 1) {
                            String name = String.valueOf(args[0]);
                            LOOKUPS.add(name);
                            Object value = BINDINGS.get(name);
                            if (value == null) {
                                throw new NameNotFoundException(name);
                            }
                            return value;
                        }
                        if (method.getName().equals("close")) {
                            return null;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }
    }

    public static class Bean {
        @Resource(lookup = "java:comp/env/greeting")
        Object lookedUp;

        @Resource(name = "greeting")
        Object named;

         @Resource
        UserTransaction transaction;

        Object setter;

        @Resource(lookup = "java:comp/env/greeting")
        static Object staticField;

        @Resource(lookup = "java:comp/env/greeting")
        void setSetter(Object value) {
            this.setter = value;
        }
    }

    public static class SubBean extends Bean {
        @Resource(lookup = "java:comp/env/sub")
        Object sub;
    }

    public static class Unresolvable {
        @Resource(lookup = "java:comp/env/missing")
        Object missing;
    }

    public static class UnknownType {
        @Resource
        Thread thread;
    }

    private final ResourceInjectionContributor contributor = new ResourceInjectionContributor();

    @BeforeAll
    static void installFactory() {
        System.setProperty("java.naming.factory.initial", MapInitialContextFactory.class.getName());
    }

    @AfterAll
    static void uninstallFactory() {
        System.clearProperty("java.naming.factory.initial");
    }

    @BeforeEach
    void resetBindings() {
        MapInitialContextFactory.BINDINGS.clear();
        MapInitialContextFactory.LOOKUPS.clear();
        MapInitialContextFactory.BINDINGS.put("java:comp/env/greeting", "hello");
        MapInitialContextFactory.BINDINGS.put("java:comp/env/sub", "sub-value");
        MapInitialContextFactory.BINDINGS.put("java:comp/UserTransaction", fakeUserTransaction());
    }

    @Test
    void lookupNameAndTypeResolutionInjectTheFields() {
        var bean = new Bean();

        contributor.contribute(bean, Bean.class);

        assertEquals("hello", bean.lookedUp, "lookup() resolves as-is");
        assertEquals("hello", bean.named, "name() falls back to java:comp/env/");
        assertSame(MapInitialContextFactory.BINDINGS.get("java:comp/UserTransaction"), bean.transaction,
                "the type resolves to the well-known platform name");
    }

    @Test
    void resourceMethodsAreInjectedAndStaticFieldsSkipped() {
        var bean = new Bean();

        contributor.contribute(bean, Bean.class);

        assertEquals("hello", bean.setter, "a single-argument @Resource method is invoked");
        assertNull(Bean.staticField, "static members are never injected");
    }

    @Test
    void superclassMembersAreInjectedFirst() {
        var bean = new SubBean();

        contributor.contribute(bean, SubBean.class);

        assertEquals("hello", bean.lookedUp, "the superclass field is injected");
        assertEquals("sub-value", bean.sub, "the subclass field is injected");
        var lookups = MapInitialContextFactory.LOOKUPS;
        assertTrue(lookups.indexOf("java:comp/env/greeting") < lookups.indexOf("java:comp/env/sub"),
                "superclass members are resolved first: " + lookups);
    }

    @Test
    void anUnresolvableLookupFailsLoudly() {
        var bean = new Unresolvable();

        var failure = assertThrows(IllegalStateException.class, () -> contributor.contribute(bean, Unresolvable.class));
        assertTrue(failure.getMessage().contains("java:comp/env/missing"),
                "the message names the unbound resource: " + failure.getMessage());
    }

    @Test
    void anUnknownTypeWithoutBindingIsLeftUnset() {
        var bean = new UnknownType();

        contributor.contribute(bean, UnknownType.class);

        assertNull(bean.thread, "no well-known name, no container: the member stays unset");
    }

    private static UserTransaction fakeUserTransaction() {
        return (UserTransaction) Proxy.newProxyInstance(ResourceInjectionContributorTest.class.getClassLoader(),
                new Class<?>[] {UserTransaction.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getStatus")) {
                        return 0;
                    }
                    return null;
                });
    }
}
