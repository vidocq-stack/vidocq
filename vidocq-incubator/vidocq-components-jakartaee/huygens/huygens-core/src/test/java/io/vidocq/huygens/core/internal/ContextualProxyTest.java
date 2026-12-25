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
package io.vidocq.huygens.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * H2 (PLAN.md): {@code ContextService.createContextualProxy} — primary path: a proxy
 * class generated with the Class-File API (no {@link java.lang.reflect.Proxy}); fallback:
 * the JDK dynamic proxy, documented, for stacks where generation cannot run. Both apply
 * the context captured at creation around every interface method invocation.
 */
class ContextualProxyTest {

    public interface Greeter {
        String greet(String name);

        default String greetDefault() {
            return "default";
        }

        int add(int a, int b);

        long wide(long x);
    }

    public interface Farewell {
        String bye();
    }

    public interface Exploding {
        void boom();
    }

    public interface SerializableGreeter extends Greeter, Serializable {
    }

    public static class GreeterImpl implements Greeter, Farewell {
        private final RecordingThreadContextProvider provider;

        public GreeterImpl(RecordingThreadContextProvider provider) {
            this.provider = provider;
        }

        @Override
        public String greet(String name) {
            return provider.state.get() + ":" + name;
        }

        @Override
        public int add(int a, int b) {
            return a + b;
        }

        @Override
        public long wide(long x) {
            return x * 2;
        }

        @Override
        public String bye() {
            return "bye";
        }

        @Override
        public String toString() {
            return "GreeterImpl";
        }
    }

    public static class ExplodingImpl implements Exploding {
        @Override
        public void boom() {
            throw new IllegalStateException("boom");
        }
    }

    public static class SerializableGreeterImpl extends GreeterImpl implements SerializableGreeter {
        public SerializableGreeterImpl(RecordingThreadContextProvider provider) {
            super(provider);
        }
    }

    private static ContextualProxyFactory factoryWith(RecordingThreadContextProvider provider) {
        return new ContextualProxyFactory(ContextCapture.of(List.of(provider)));
    }

    @Test
    void theGeneratedProxyDelegatesAndAppliesTheCapturedContext() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        provider.state.set("alice");
        var proxy = (Greeter) factory.create(new GreeterImpl(provider), null, Greeter.class);
        provider.state.set("bob");

        assertEquals("alice:bob", proxy.greet("bob"), "the call runs under the context captured at creation");
        assertEquals("bob", provider.state.get(), "the previous context is restored after the call");
        assertFalse(Proxy.isProxyClass(proxy.getClass()),
                "the primary path is a Class-File API generated class, not a JDK dynamic proxy");
    }

    @Test
    void defaultMethodsAreDispatchedWithTheContextToo() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        provider.state.set("alice");
        var proxy = (Greeter) factory.create(new GreeterImpl(provider), null, Greeter.class);
        provider.state.set("bob");

        assertEquals("default", proxy.greetDefault());
        assertTrue(provider.events.stream().anyMatch(e -> e.startsWith("begin=")),
                "the default method invocation is wrapped like any other: " + provider.events);
    }

    @Test
    void primitiveAndWideTypesRoundTrip() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        var proxy = (Greeter) factory.create(new GreeterImpl(provider), null, Greeter.class);

        assertEquals(5, proxy.add(2, 3));
        assertEquals(42L, proxy.wide(21L));
    }

    @Test
    void severalInterfacesAtOnce() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        var proxy = factory.create(new GreeterImpl(provider), null, Greeter.class, Farewell.class);

        assertEquals("bye", ((Farewell) proxy).bye());
        assertEquals("null:x", ((Greeter) proxy).greet("x"));
    }

    @Test
    void exceptionsPropagateAndTheContextIsRestored() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        provider.state.set("alice");
        var proxy = (Exploding) factory.create(new ExplodingImpl(), null, Exploding.class);
        provider.state.set("bob");

        assertThrows(IllegalStateException.class, proxy::boom);
        assertEquals("bob", provider.state.get(), "the context is restored even when the call throws");
        assertTrue(provider.events.stream().anyMatch(e -> e.startsWith("end=")),
                "the restorer ran on the exceptional path: " + provider.events);
    }

    @Test
    void executionPropertiesTravelToTheProviderAndBack() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        var proxy = factory.create(new GreeterImpl(provider), Map.of("k", "v"), Greeter.class);

        assertEquals(Map.of("k", "v"), provider.lastProps, "the provider receives the properties at capture");
        assertEquals(Map.of("k", "v"), ((ContextualProxy) proxy).executionProperties());
    }

    @Test
    void createdWithoutPropertiesReadsNull() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        var proxy = factory.create(new GreeterImpl(provider), null, Greeter.class);

        assertNull(((ContextualProxy) proxy).executionProperties());
    }

    @Test
    void anInstanceNotImplementingTheInterfaceIsRejected() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        var foreign = new Object();
        assertThrows(IllegalArgumentException.class,
                () -> factory.create(foreign, null, Greeter.class));
    }

    @Test
    void aSerializableInterfaceIsRefused() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        var serializableImpl = new SerializableGreeterImpl(provider);
        assertThrows(UnsupportedOperationException.class,
                () -> factory.create(serializableImpl, null, SerializableGreeter.class));
    }

    @Test
    void theFallbackProxyWorksWhenGenerationFails() {
        var provider = new RecordingThreadContextProvider();
        var factory = new ContextualProxyFactory(ContextCapture.of(List.of(provider)),
                interfaces -> {
                    throw new IllegalStateException("codegen unavailable on this stack");
                });
        provider.state.set("alice");
        var proxy = (Greeter) factory.create(new GreeterImpl(provider), null, Greeter.class);
        provider.state.set("bob");

        assertTrue(Proxy.isProxyClass(proxy.getClass()), "the fallback is the documented JDK dynamic proxy");
        assertEquals("alice:bob", proxy.greet("bob"), "same dispatch semantics as the generated path");
        assertEquals("bob", provider.state.get());
    }

    @Test
    void objectMethodsDelegateToTheInstance() {
        var provider = new RecordingThreadContextProvider();
        var factory = factoryWith(provider);
        var impl = new GreeterImpl(provider);
        var proxy = factory.create(impl, null, Greeter.class);

        assertEquals("GreeterImpl", proxy.toString());
        assertEquals(impl.hashCode(), proxy.hashCode());
        assertEquals(proxy, impl);
    }
}
