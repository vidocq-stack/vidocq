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

import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The {@link Feature} and {@link DynamicFeature} service providers of a deployment (Jakarta REST 4.0 §4.1.2): the stack
 * registers those {@code ServiceLoader} finds through the context class loader, and through the class loader of the
 * API, unless the {@code Application} sets {@code jakarta.ws.rs.loadServices} to {@code false}. A provider constrained
 * to the client is no feature of the server. The builder loaded none, so a feature an application ships in
 * {@code META-INF/services} never ran (BUG-20261218-05).
 */
class FeatureServicesTest {

    private static final String STAMP = "X-Stamp";
    private static final String DYNAMIC = "X-Dynamic";

    @TempDir
    java.nio.file.Path services;

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void resetCounts() {
        Counts.FEATURE.set(0);
        Counts.CLIENT.set(0);
    }

    // ---------------------------------------------------------------- fixtures

    /** What the features count; a class the application loader leaves to its parent, so every copy shares it. */
    public static final class Counts {
        public static final AtomicInteger FEATURE = new AtomicInteger();
        public static final AtomicInteger CLIENT = new AtomicInteger();

        private Counts() {
        }
    }

    @Path("probe")
    public static class Probe {
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String get() {
            return "probe";
        }
    }

    public static class StampFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle(STAMP, "feature");
        }
    }

    public static class DynamicStampFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle(DYNAMIC, "dynamic");
        }
    }

    public static class ServiceFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            Counts.FEATURE.incrementAndGet();
            context.register(StampFilter.class);
            return true;
        }
    }

    public static class ServiceDynamicFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo resource, FeatureContext context) {
            context.register(DynamicStampFilter.class);
        }
    }

    @ConstrainedTo(RuntimeType.CLIENT)
    public static class ClientFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            Counts.CLIENT.incrementAndGet();
            context.register(StampFilter.class);
            return true;
        }
    }

    /**
     * The class loader of an application on the class path: it lists providers in {@code META-INF/services}, and
     * defines them itself, in its unnamed module, from the bytes of the test classes. {@code ServiceLoader} ignores a
     * provider a service file names when its class is in a named module, as the test classes are.
     */
    private static final class ApplicationLoader extends ClassLoader {
        private final java.nio.file.Path root;
        private final Set<String> defined;

        ApplicationLoader(java.nio.file.Path root, Map<Class<?>, List<Class<?>>> providers) {
            super(FeatureServicesTest.class.getClassLoader());
            this.root = root;
            this.defined = new java.util.HashSet<>();
            providers.forEach((service, classes) -> {
                StringBuilder file = new StringBuilder();
                for (Class<?> c : classes) {
                    file.append(c.getName()).append('\n');
                    defined.add(c.getName());
                }
                try {
                    java.nio.file.Path directory = root.resolve("META-INF/services");
                    Files.createDirectories(directory);
                    Files.writeString(directory.resolve(service.getName()), file, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!defined.contains(name)) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) return loaded;
                try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    if (in == null) throw new ClassNotFoundException(name);
                    byte[] bytes = in.readAllBytes();
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        }

        @Override
        protected Enumeration<URL> findResources(String name) throws IOException {
            java.nio.file.Path file = root.resolve(name);
            return Files.isRegularFile(file)
                    ? Collections.enumeration(List.of(file.toUri().toURL()))
                    : Collections.emptyEnumeration();
        }
    }

    // ------------------------------------------------------------------ helpers

    private ApplicationLoader loader(Map<Class<?>, List<Class<?>>> providers) {
        return new ApplicationLoader(services, providers);
    }

    private static Application application(Set<Class<?>> classes, Map<String, Object> properties) {
        return new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return classes;
            }

            @Override
            public Map<String, Object> getProperties() {
                return properties;
            }
        };
    }

    /** The stack built while {@code loader} is the context class loader, as a host builds the one of an application. */
    private static CassiniStack build(ClassLoader loader, Application application) {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            return new CassiniStackBuilderImpl().application(application).build();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private static InMemoryExchange probe(CassiniStack stack) {
        InMemoryExchange exchange = InMemoryExchange.get("/probe");
        stack.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(200, exchange.status());
        return exchange;
    }

    // -------------------------------------------------------------------- tests

    @Test
    void aFeatureTheServicesListIsConfigured() {
        CassiniStack stack = build(loader(Map.of(Feature.class, List.of(ServiceFeature.class))),
                application(Set.of(Probe.class), Map.of()));
        assertEquals("feature", probe(stack).responseHeader(STAMP));
        assertEquals(1, Counts.FEATURE.get());
    }

    @Test
    void aDynamicFeatureTheServicesListBindsItsFilters() {
        CassiniStack stack = build(loader(Map.of(DynamicFeature.class, List.of(ServiceDynamicFeature.class))),
                application(Set.of(Probe.class), Map.of()));
        assertEquals("dynamic", probe(stack).responseHeader(DYNAMIC));
    }

    @Test
    void anApplicationTurnsTheServicesOff() {
        CassiniStack stack = build(loader(Map.of(Feature.class, List.of(ServiceFeature.class),
                        DynamicFeature.class, List.of(ServiceDynamicFeature.class))),
                application(Set.of(Probe.class), Map.of("jakarta.ws.rs.loadServices", false)));
        InMemoryExchange exchange = probe(stack);
        assertNull(exchange.responseHeader(STAMP));
        assertNull(exchange.responseHeader(DYNAMIC));
        assertEquals(0, Counts.FEATURE.get());
    }

    @Test
    void aFeatureConstrainedToTheClientIsLeftOut() {
        CassiniStack stack = build(loader(Map.of(Feature.class, List.of(ClientFeature.class))),
                application(Set.of(Probe.class), Map.of()));
        assertNull(probe(stack).responseHeader(STAMP));
        assertEquals(0, Counts.CLIENT.get());
    }

    @Test
    void aFeatureTheApplicationListsTooIsConfiguredOnce() throws ClassNotFoundException {
        ApplicationLoader loader = loader(Map.of(Feature.class, List.of(ServiceFeature.class)));
        Class<?> listed = loader.loadClass(ServiceFeature.class.getName());
        CassiniStack stack = build(loader, application(Set.of(Probe.class, listed), Map.of()));
        assertEquals("feature", probe(stack).responseHeader(STAMP));
        assertEquals(1, Counts.FEATURE.get());
    }
}
