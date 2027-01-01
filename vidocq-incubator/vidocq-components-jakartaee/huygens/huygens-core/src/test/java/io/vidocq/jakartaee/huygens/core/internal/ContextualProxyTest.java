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
package io.vidocq.jakartaee.huygens.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import io.vidocq.jakartaee.huygens.core.spi.ContextRunner;
import io.vidocq.jakartaee.huygens.core.spi.ContextualProxyInfo;
import io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The contextual proxies of {@link ContextualProxies}: the lookup of a
 * {@link ContextualProxyProvider}, the {@code reflect.Proxy} fallback, the
 * context applied on each method call, and the execution properties.
 */
class ContextualProxyTest {

    // --- test fixtures -------------------------------------------------------

    interface Greeting {
        String greet(String name);
    }

    interface Farewell {
        String farewell(String name);
    }

    interface ThrowingAnything {
        void run() throws Throwable;
    }

    @Test
    void reflectiveProxyRethrowsABareThrowable() {
        Throwable failure = new Throwable("neither an exception nor an error");
        ThrowingAnything instance = () -> {
            throw failure;
        };
        Object proxy = ContextualProxies.createProxy(List.of(), settings(), instance,
                Map.of(), List.of(ThrowingAnything.class), List.of());

        Throwable thrown = assertThrows(Throwable.class, ((ThrowingAnything) proxy)::run);

        assertSame(failure, thrown);
    }

    interface Throwing {
        String call() throws Exception;
    }

    static class Greeter implements Greeting, Farewell {
        @Override
        public String greet(String name) {
            return "Hello, " + name;
        }

        @Override
    public String farewell(String name) {
            return "Goodbye, " + name;
        }
    }

    static class Thrower implements Throwing {
        @Override
        public String call() throws Exception {
            throw new Exception("checked");
        }
    }

    /** A thread context provider under the type "Test", holding a ThreadLocal value. */
    private static final class TestContext implements ThreadContextProvider {
        static final String TYPE = "Test";
        final ThreadLocal<String> value = new ThreadLocal<>();

        @Override
        public String getThreadContextType() {
            return TYPE;
        }

        @Override
        public ThreadContextSnapshot currentContext(Map<String, String> props) {
            String captured = value.get();
            return () -> {
                String previous = value.get();
                value.set(captured);
                return (ThreadContextRestorer) () -> value.set(previous);
            };
        }

        @Override
        public ThreadContextSnapshot clearedContext(Map<String, String> props) {
            return () -> {
                String previous = value.get();
                value.remove();
                return (ThreadContextRestorer) () -> value.set(previous);
            };
        }
    }

    private static ContextServiceSettings settings() {
        return ContextServiceSettings.defaults();
    }

    /** A provider that records the properties it is given, under the type {@code type}. */
    private static final class RecordingContext implements ThreadContextProvider {
        private final String type;
        Map<String, String> currentProps;
        Map<String, String> clearedProps;

        RecordingContext(String type) {
            this.type = type;
        }

        @Override
        public String getThreadContextType() {
            return type;
        }

        @Override
        public ThreadContextSnapshot currentContext(Map<String, String> props) {
            currentProps = props;
            return () -> () -> {
            };
        }

        @Override
        public ThreadContextSnapshot clearedContext(Map<String, String> props) {
            clearedProps = props;
            return () -> () -> {
            };
        }
    }

    // --- tests ---------------------------------------------------------------

    @Test
    void methodRunsInTheCapturedContext() {
        TestContext testContext = new TestContext();
        testContext.value.set("captured");
        Greeter instance = new Greeter() {
            @Override
            public String greet(String name) {
                return testContext.value.get();
            }
        };
        Object proxy = ContextualProxies.createProxy(List.of(testContext), settings(), instance,
                Map.of(), List.of(Greeting.class), List.of());
        testContext.value.set("changed");

        String result = ((Greeting) proxy).greet("World");

        assertEquals("captured", result);
    }

    @Test
    void severalInterfaces() {
        Greeter instance = new Greeter();
        Object proxy = ContextualProxies.createProxy(List.of(), settings(), instance,
                Map.of(), List.of(Greeting.class, Farewell.class), List.of());

        assertEquals("Hello, World", ((Greeting) proxy).greet("World"));
        assertEquals("Goodbye, World", ((Farewell) proxy).farewell("World"));
    }

    @Test
    void aClassOrANonImplementedInterfaceIsRefused() {
        Greeter instance = new Greeter();
        List<ThreadContextProvider> noProviders = List.of();
        ContextServiceSettings settings = settings();
        Map<String, String> noProperties = Map.of();
        List<Class<?>> aClass = List.of(String.class);
        List<Class<?>> notImplemented = List.of(Greeting.class, Throwing.class);
        List<ContextualProxyProvider> noProxyProviders = List.of();

        assertThrows(IllegalArgumentException.class, () -> ContextualProxies.createProxy(
                noProviders, settings, instance, noProperties, aClass, noProxyProviders));
        assertThrows(IllegalArgumentException.class, () -> ContextualProxies.createProxy(
                noProviders, settings, instance, noProperties, notImplemented, noProxyProviders));
    }

    @Test
    void objectMethodsReachTheInstanceWithoutContext() {
        TestContext testContext = new TestContext();
        testContext.value.set("captured");
        Greeter instance = new Greeter();
        Object proxy = ContextualProxies.createProxy(List.of(testContext), settings(), instance,
                Map.of(), List.of(Greeting.class), List.of());
        testContext.value.set("changed");

        // Object methods must reach the instance without entering the captured context.
        assertEquals(instance.toString(), proxy.toString());
        assertEquals(instance.hashCode(), proxy.hashCode());
        assertEquals(proxy, instance);
        assertNotSame(instance, proxy);
    }

    @Test
    void checkedExceptionComesOutUnwrapped() {
        Thrower instance = new Thrower();
        Object proxy = ContextualProxies.createProxy(List.of(), settings(), instance,
                Map.of(), List.of(Throwing.class), List.of());

        Exception thrown = assertThrows(Exception.class, ((Throwing) proxy)::call);

        assertEquals("checked", thrown.getMessage());
    }

    @Test
    void executionPropertiesAreReturned() {
        Greeter instance = new Greeter();
        Map<String, String> properties = Map.of("vendor_a.key", "value");
        Object proxy = ContextualProxies.createProxy(List.of(), settings(), instance,
                properties, List.of(Greeting.class), List.of());

        Map<String, String> returned = ContextualProxies.getExecutionProperties(proxy);

        assertEquals(properties, returned);
    }

    @Test
    void getExecutionPropertiesOfAForeignObjectIsRefused() {
        Object foreign = new Object();
        assertThrows(IllegalArgumentException.class, () -> ContextualProxies.getExecutionProperties(foreign));
        assertThrows(IllegalArgumentException.class, () -> ContextualProxies.getExecutionProperties(null));
    }

    @Test
    void executionPropertiesReachTheThreadContextProvidersOfAProxy() {
        RecordingContext propagated = new RecordingContext("Propagated");
        RecordingContext cleared = new RecordingContext("Cleared");
        ContextServiceSettings settings = new ContextServiceSettings(Set.of("Propagated"), Set.of("Cleared"), Set.of());
        Greeter instance = new Greeter();
        Map<String, String> properties = Map.of("vendor_a.key", "value");

        ContextualProxies.createProxy(List.of(propagated, cleared), settings, instance,
                properties, List.of(Greeting.class), List.of());

        assertEquals(properties, propagated.currentProps);
        assertEquals(properties, cleared.clearedProps);
    }

    @Test
    void theRunnerGivenToAProviderCarriesTheExecutionProperties() {
        Greeter instance = new Greeter();
        Map<String, String> properties = Map.of("vendor_a.key", "value");
        List<ContextRunner> runners = new ArrayList<>();
        ContextualProxyProvider provider = (interfaces, target, context) -> {
            runners.add(context);
            return null;
        };

        ContextualProxies.createProxy(List.of(), settings(), instance,
                properties, List.of(Greeting.class), List.of(provider));

        assertEquals(1, runners.size());
        assertEquals(properties, runners.get(0).executionProperties());
    }

    @Test
    void theDefaultExecutionPropertiesOfARunnerAreEmpty() {
        ContextRunner runner = () -> () -> {
        };

        assertEquals(Map.of(), runner.executionProperties());
    }

    @Test
    void getExecutionPropertiesAcceptsAContextualProxyInfo() {
        Greeter instance = new Greeter();
        Map<String, String> properties = Map.of("vendor_a.key", "value");
        // The shape of a generated proxy: a ContextualProxyInfo carrying the properties of the call.
        ContextualProxyProvider provider = (interfaces, target, context) -> (ContextualProxyInfo) () -> properties;

        Object proxy = ContextualProxies.createProxy(List.of(), settings(), instance,
                properties, List.of(Greeting.class), List.of(provider));

        assertEquals(properties, ContextualProxies.getExecutionProperties(proxy));
    }

    @Test
    void aProviderIsPreferredToTheFallback() {
        Greeter instance = new Greeter();
        ContextualProxyProvider provider = (interfaces, target, context) -> {
            if (interfaces.equals(List.of(Greeting.class))) {
                return (Greeting) name -> "provided:" + name;
            }
            return null;
        };

        Object proxy = ContextualProxies.createProxy(List.of(), settings(), instance,
                Map.of(), List.of(Greeting.class), List.of(provider));

        assertEquals("provided:World", ((Greeting) proxy).greet("World"));
    }

    @Test
    void theFallbackWarnsOnce() {
        System.Logger original = ReflectiveProxy.logger;
        List<String> messages = new ArrayList<>();
        ReflectiveProxy.logger = new System.Logger() {
            @Override
            public String getName() {
                return "test";
            }

            @Override
            public boolean isLoggable(Level level) {
                return true;
            }

            @Override
            public void log(Level level, java.util.ResourceBundle bundle, String msg, Throwable thrown) {
                messages.add(level.name() + ":" + msg);
            }

            @Override
            public void log(Level level, java.util.ResourceBundle bundle, String msg, Object... params) {
                messages.add(level.name() + ":" + msg);
            }
        };
        ReflectiveProxy.warned.clear();
        try {
            Greeter instance = new Greeter();
            ContextualProxies.createProxy(List.of(), settings(), instance,
                    Map.of(), List.of(Greeting.class), List.of());
            ContextualProxies.createProxy(List.of(), settings(), instance,
                    Map.of(), List.of(Greeting.class), List.of());

            assertEquals(1, messages.size());
            assertTrue(messages.get(0).startsWith("WARNING:"), messages.get(0));
            assertTrue(messages.get(0).contains("Greeting"), messages.get(0));
        } finally {
            ReflectiveProxy.logger = original;
        }
    }
}
