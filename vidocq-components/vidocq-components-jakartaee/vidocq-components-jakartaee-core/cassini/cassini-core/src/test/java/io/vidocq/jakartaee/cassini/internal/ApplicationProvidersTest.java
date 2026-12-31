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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The providers an {@link Application} lists and the ones a {@link Feature} registers run (Jakarta REST 4.0 §2.1,
 * §4.1, {@code Feature}): a class or a singleton of {@code getClasses()} or {@code getSingletons()} that implements a
 * provider interface is a provider without {@code @Provider}, which only marks a class for discovery, and a
 * {@code Feature} is configured when the stack is built. Both were left out silently, so that an authentication
 * filter registered this way did not run (vidocq-security-scans#101). A provider that cannot be made and a feature that
 * fails stop the build instead of leaving the application open.
 */
class ApplicationProvidersTest {

    private static final String TEXT = MediaType.TEXT_PLAIN;
    private static final String TOKEN = "X-Token";
    private static final String SECRET = "secret";
    private static final String STAMP = "X-Stamp";
    private static final String PROBE = "probe";

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void resetCounters() {
        CountedFeature.CONFIGURED.set(0);
    }

    // ---------------------------------------------------------------- fixtures

    @Path("secret")
    public static class Secret {
        @GET
        @Produces(TEXT)
        public String get() {
            return SECRET;
        }
    }

    /** An authentication check without {@code @Provider}. */
    public static final class TokenCheck implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            if (!SECRET.equals(request.getHeaderString(TOKEN))) {
                request.abortWith(Response.status(Response.Status.UNAUTHORIZED).build());
            }
        }
    }

    /** Registers the check by its class. */
    public static final class TokenFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(TokenCheck.class);
            return true;
        }
    }

    /** Registers the check by an instance. */
    public static final class TokenInstanceFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(new TokenCheck());
            return true;
        }
    }

    /** Registers another feature, which registers the check. */
    public static final class OuterFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(TokenFeature.class);
            return true;
        }
    }

    /** Binds the check to every resource method, through a dynamic feature it registers. */
    public static final class DynamicTokenFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register((DynamicFeature) (ResourceInfo info, FeatureContext method) -> method.register(TokenCheck.class));
            return true;
        }
    }

    /** Counts its configurations, and registers the check. */
    @Provider
    public static final class CountedFeature implements Feature {
        static final AtomicInteger CONFIGURED = new AtomicInteger();

        @Override
        public boolean configure(FeatureContext context) {
            CONFIGURED.incrementAndGet();
            context.register(CountedFeature.class);
            context.register(TokenCheck.class);
            return true;
        }
    }

    /** Registers the check only when the server runs it and the application's property asks for it. */
    public static final class ConfiguredFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            if (context.getConfiguration().getRuntimeType() != RuntimeType.SERVER) return false;
            if (!Boolean.TRUE.equals(context.getConfiguration().getProperty("token.required"))) return false;
            context.register(TokenCheck.class);
            return true;
        }
    }

    public static final class FailingFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            throw new IllegalStateException("no key store");
        }
    }

    /** A filter with no constructor without arguments. */
    @Provider
    public static final class UnmakeableCheck implements ContainerRequestFilter {
        private final String realm;

        public UnmakeableCheck(String realm) {
            this.realm = realm;
        }

        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(Response.Status.UNAUTHORIZED)
                    .header("WWW-Authenticate", "Bearer realm=\"" + realm + "\"").build());
        }
    }

    public static final class UnmakeableFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(UnmakeableCheck.class);
            return true;
        }
    }

    /** Adds one value to a response header, so that a filter registered twice shows. */
    public static final class Stamp implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().add(STAMP, "stamped");
        }
    }

    /** Registers through every overload, and records what its configuration says. */
    public static final class ProbeFeature implements Feature {
        static final Map<String, Object> SEEN = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public boolean configure(FeatureContext context) {
            Stamp stamp = new Stamp();
            context.register(TokenFeature.class, Priorities.AUTHENTICATION)
                    .register(Stamp.class, ContainerResponseFilter.class)
                    .register(Stamp.class, Map.<Class<?>, Integer>of(ContainerResponseFilter.class, Priorities.USER))
                    .register(stamp, Priorities.USER)
                    .register(new Stamp(), ContainerResponseFilter.class)
                    .register(new Stamp(), Map.<Class<?>, Integer>of(ContainerResponseFilter.class, Priorities.USER))
                    .register((Object) null)
                    .property(PROBE, "on");
            Configuration configuration = context.getConfiguration();
            SEEN.put("enabled", configuration.isEnabled(TokenFeature.class));
            SEEN.put("this enabled", configuration.isEnabled(this));
            SEEN.put("class registered", configuration.isRegistered(TokenCheck.class));
            SEEN.put("instance registered", configuration.isRegistered(stamp));
            SEEN.put("classes", configuration.getClasses().contains(Stamp.class));
            SEEN.put("instances", configuration.getInstances().contains(stamp));
            SEEN.put("contracts", configuration.getContracts(Stamp.class).isEmpty());
            SEEN.put("property", configuration.getProperty(PROBE));
            SEEN.put("names", configuration.getPropertyNames().contains(PROBE));
            SEEN.put("properties", configuration.getProperties().get(PROBE));
            context.property(PROBE, null);
            SEEN.put("removed", !configuration.getPropertyNames().contains(PROBE));
            return true;
        }
    }

    @Path("open")
    public static class Open {
        @GET
        @Produces(TEXT)
        public String get() {
            return "open";
        }
    }

    /** No provider interface. */
    public static final class Plain {
    }

    /** Registers a resource and a class of no provider interface, which are left out. */
    public static final class StrayFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(Secret.class).register(Plain.class).register(new Plain());
            return true;
        }
    }

    private static CassiniStack stack(Set<Class<?>> classes, Set<Object> singletons, Map<String, Object> properties) {
        return new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return classes;
            }

            // getSingletons is deprecated, and still the way an Application lists an instance (§2.3.2)
            @SuppressWarnings("java:S1874")
            @Override
            public Set<Object> getSingletons() {
                return singletons;
            }

            @Override
            public Map<String, Object> getProperties() {
                return properties;
            }
        }).build();
    }

    private static CassiniStack withClasses(Class<?>... classes) {
        return stack(Set.of(classes), Set.of(), Map.of());
    }

    private static int status(CassiniStack stack, String token) {
        InMemoryExchange exchange = InMemoryExchange.get("/secret");
        if (token != null) exchange.header(TOKEN, token);
        stack.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange.status();
    }

    private static void assertGuarded(CassiniStack stack) {
        assertEquals(401, status(stack, null), "without the token");
        assertEquals(401, status(stack, "wrong"), "with a wrong token");
        assertEquals(200, status(stack, SECRET), "with the token");
    }

    // ------------------------------------------------------------------- tests

    @Test
    void aFilterTheApplicationListsWithoutProviderRuns() {
        assertGuarded(withClasses(Secret.class, TokenCheck.class));
    }

    @Test
    void aFilterSingletonWithoutProviderRuns() {
        assertGuarded(stack(Set.of(Secret.class), Set.of(new TokenCheck()), Map.of()));
    }

    @Test
    void aFeatureTheApplicationListsIsConfigured() {
        assertGuarded(withClasses(Secret.class, TokenFeature.class));
        assertGuarded(withClasses(Secret.class, TokenInstanceFeature.class));
        assertGuarded(stack(Set.of(Secret.class), Set.of(new TokenFeature()), Map.of()));
    }

    @Test
    void aFeatureAnotherFeatureRegistersIsConfigured() {
        assertGuarded(withClasses(Secret.class, OuterFeature.class));
    }

    @Test
    void aDynamicFeatureAFeatureRegistersBindsItsFilters() {
        assertGuarded(withClasses(Secret.class, DynamicTokenFeature.class));
    }

    @Test
    void aFeatureIsConfiguredOnce() {
        assertGuarded(withClasses(Secret.class, CountedFeature.class));
        assertEquals(1, CountedFeature.CONFIGURED.get());
    }

    @Test
    void aFeatureSeesTheServerAndThePropertiesOfTheApplication() {
        assertGuarded(stack(Set.of(Secret.class, ConfiguredFeature.class), Set.of(), Map.of("token.required", true)));
        assertEquals(200, status(withClasses(Secret.class, ConfiguredFeature.class), null),
                "without the property the feature registers nothing");
    }

    @Test
    void aFeatureGivenToTheBuilderIsConfigured() {
        CassiniStack stack = new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(Secret.class);
            }
        }).provider(new TokenFeature()).build();
        assertGuarded(stack);
    }

    @Test
    void theConfigurationOfAFeatureSeesWhatTheFeaturesRegistered() {
        ProbeFeature.SEEN.clear();
        CassiniStack stack = withClasses(Secret.class, ProbeFeature.class);
        assertGuarded(stack);
        InMemoryExchange exchange = InMemoryExchange.get("/secret").header(TOKEN, SECRET);
        stack.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(List.of("stamped"), exchange.responseHeaders().get(STAMP), "a class registered twice runs once");
        Map<String, Object> seen = ProbeFeature.SEEN;
        assertEquals(true, seen.get("enabled"));
        assertEquals(false, seen.get("this enabled"), "a feature is enabled once its configure returned");
        assertEquals(true, seen.get("class registered"));
        assertEquals(true, seen.get("instance registered"));
        assertEquals(true, seen.get("classes"));
        assertEquals(true, seen.get("instances"));
        assertEquals(true, seen.get("contracts"));
        assertEquals("on", seen.get("property"));
        assertEquals(true, seen.get("names"));
        assertEquals("on", seen.get("properties"));
        assertEquals(true, seen.get("removed"));
    }

    @Test
    void aResourceOrAPlainClassAFeatureRegistersIsLeftOut() {
        CassiniStack stack = withClasses(Open.class, StrayFeature.class);
        assertEquals(404, status(stack, null), "a feature registers providers, not resources");
        InMemoryExchange open = InMemoryExchange.get("/open");
        stack.adapter().dispatch(open).toCompletableFuture().join();
        assertEquals(200, open.status());
    }

    @Test
    void aFeatureThatFailsStopsTheBuild() {
        var failure = assertThrows(IllegalStateException.class, () -> withClasses(Secret.class, FailingFeature.class));
        assertTrue(failure.getMessage().contains(FailingFeature.class.getName()), failure.getMessage());
    }

    @Test
    void aProviderThatCannotBeMadeStopsTheBuild() {
        var listed = assertThrows(IllegalStateException.class, () -> withClasses(Secret.class, UnmakeableCheck.class));
        assertTrue(listed.getMessage().contains(UnmakeableCheck.class.getName()), listed.getMessage());
        var registered = assertThrows(IllegalStateException.class,
                () -> withClasses(Secret.class, UnmakeableFeature.class));
        assertTrue(registered.getMessage().contains(UnmakeableCheck.class.getName()), registered.getMessage());
    }
}
