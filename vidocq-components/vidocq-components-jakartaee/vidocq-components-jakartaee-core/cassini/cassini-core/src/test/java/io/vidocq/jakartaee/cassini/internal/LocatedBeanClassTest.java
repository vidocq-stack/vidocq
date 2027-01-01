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
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.jakartaee.cassini.spi.security.LocatorGuard;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Jakarta REST 4.0 §3.4.1, §6.5.2: a sub-resource locator may return the client proxy of a bean that does not extend
 * the bean class (a class with a final method gets a proxy that only implements the bean's interfaces). The classes
 * and the methods of the bean class carry the authorization and the name bindings; the proxy carries none, and no
 * superclass of it leads to the bean class. The bean provider names it ({@code BeanProvider.beanClassOf}), and the
 * features, the bindings and the locator guards read it.
 */
class LocatedBeanClassTest {

    private static final List<String> SEEN = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void reset() {
        SEEN.clear();
    }

    /** Marks a class that only a DynamicFeature protects, as a class-level {@code @RolesAllowed} does. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface SecretClass {
    }

    @NameBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Audited {
    }

    @Provider
    public static final class SecretClassFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo resourceInfo, FeatureContext context) {
            if (resourceInfo.getResourceClass().isAnnotationPresent(SecretClass.class)) {
                context.register(new jakarta.ws.rs.container.ContainerRequestFilter() {
                    @Override
                    public void filter(ContainerRequestContext request) {
                        request.abortWith(jakarta.ws.rs.core.Response.status(403).build());
                    }
                });
            }
        }
    }

    @Provider
    @Audited
    public static final class AuditedResponseFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle("X-Audited", "yes");
        }
    }

    public interface ReportsApi {
        @GET
        @Path("all")
        String all();
    }

    /** What the container keeps: the class carries the protection. */
    @SecretClass
    public static final class SecretReports implements ReportsApi {
        @Override
        public String all() {
            return "all";
        }
    }

    @Audited
    public static final class AuditedReports implements ReportsApi {
        @Override
        public String all() {
            return "all";
        }
    }

    /** What the container hands out: an object of no class that leads to the bean class. */
    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static final class SecretReports_ClientProxy implements ReportsApi {
        @Override
        public String all() {
            return "all";
        }
    }

    @SuppressWarnings("java:S101")
    public static final class AuditedReports_ClientProxy implements ReportsApi {
        @Override
        public String all() {
            return "all";
        }
    }

    /** An intercepted subclass: it extends its bean class, whose class-level annotation the locator guard must read. */
    @SecretClass
    public static class Admin {
        @Path("deeper")
        public ReportsApi deeper() {
            return new SecretReports_ClientProxy();
        }
    }

    @SuppressWarnings("java:S101")
    public static class Admin$$Intercepted extends Admin {
    }

    /** A bean whose proxy has a locator of its own: the guard reads the class the provider names for the proxy. */
    public static class Hub {
        @Path("next")
        public ReportsApi next() {
            return new AuditedReports();
        }
    }

    @SuppressWarnings("java:S101")
    public static final class Hub_ClientProxy {
        @Path("next")
        public ReportsApi next() {
            return new AuditedReports();
        }
    }

    @Path("api")
    public static class Root {
        @Path("hub")
        public Object hub() {
            return new Hub_ClientProxy();
        }

        @Path("secret-typed")
        public ReportsApi secretTyped() {
            return new SecretReports_ClientProxy();
        }

        @Path("secret-object")
        public Object secretObject() {
            return new SecretReports_ClientProxy();
        }

        @Path("audited-typed")
        public ReportsApi auditedTyped() {
            return new AuditedReports_ClientProxy();
        }

        @Path("audited-object")
        public Object auditedObject() {
            return new AuditedReports_ClientProxy();
        }

        @Path("admin")
        public Admin admin() {
            return new Admin$$Intercepted();
        }
    }

    /** A bean provider that manages nothing and names the bean class behind the proxies. */
    private static final class Provider_ implements BeanProvider {
        @Override
        public <T> T getBean(Class<T> type) {
            throw new IllegalArgumentException("not managed: " + type);
        }

        @Override
        public Set<Class<?>> getResourceClasses() {
            return Set.of();
        }

        @Override
        public Optional<Class<?>> beanClassOf(Class<?> runtimeClass) {
            if (runtimeClass == SecretReports_ClientProxy.class) return Optional.of(SecretReports.class);
            if (runtimeClass == AuditedReports_ClientProxy.class) return Optional.of(AuditedReports.class);
            if (runtimeClass == Hub_ClientProxy.class) return Optional.of(Hub.class);
            return Optional.empty();
        }
    }

    private static final LocatorGuard RECORDER = new LocatorGuard() {
        @Override
        public void beforeLocator(Class<?> resourceClass, Method locator, SecurityContext securityContext) {
            SEEN.add(resourceClass.getSimpleName() + "#" + locator.getName());
        }
    };

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().locatorGuard(RECORDER)
            .beanProvider(new Provider_()).application(new Application() {
                @Override
                public Set<Class<?>> getClasses() {
                    return Set.of(Root.class, SecretClassFeature.class, AuditedResponseFilter.class);
                }
            }).build();

    private static InMemoryExchange get(String path) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/secret-typed/all", "/api/secret-object/all"})
    void aClassLevelAnnotationOfABeanBehindAProxyThatDoesNotExtendItStillDenies(String path) {
        InMemoryExchange ex = get(path);
        assertEquals(403, ex.status(), ex::responseText);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/audited-typed/all", "/api/audited-object/all"})
    void aClassLevelNameBindingOfABeanBehindAProxyThatDoesNotExtendItStillBindsItsFilters(String path) {
        InMemoryExchange ex = get(path);
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals("yes", ex.responseHeader("X-Audited"));
    }

    @Test
    void aLocatorGuardIsGivenTheClassBehindAContainerGeneratedSubclass() {
        get("/api/admin/deeper/all");
        assertEquals(List.of("Root#admin", "Admin#deeper"), List.copyOf(SEEN));
    }

    @Test
    void aLocatorGuardIsGivenTheBeanClassTheProviderNamesForAProxy() {
        InMemoryExchange ex = get("/api/hub/next/all");
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals(List.of("Root#hub", "Hub#next"), List.copyOf(SEEN));
    }
}
