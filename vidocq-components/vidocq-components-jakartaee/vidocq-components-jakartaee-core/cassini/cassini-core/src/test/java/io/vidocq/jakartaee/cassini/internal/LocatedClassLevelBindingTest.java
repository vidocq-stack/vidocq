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
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Jakarta REST 4.0 §3.4.1, §6.5.2 and §6.5.5: a sub-resource locator may return a CDI client proxy of a bean whose
 * <em>class</em> carries the authorization ({@code @RolesAllowed}, {@code @DenyAll}) or a name binding, with no
 * annotation on its methods. The proxy class carries none of them: the features and the bindings must read the class
 * the proxy stands for, whether the locator returns {@code Object} or declares the bean type (scan finding
 * {@code 20261203-F26} of vidocq-security-scans, BUG-20261207-01).
 */
class LocatedClassLevelBindingTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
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

    /** Denies every method of a class that carries {@link SecretClass}, reading the class as ResourceInfo names it. */
    @Provider
    public static final class SecretClassFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo resourceInfo, FeatureContext context) {
            if (resourceInfo.getResourceClass().isAnnotationPresent(SecretClass.class)) {
                context.register(new DenyFilter());
            }
        }
    }

    public static final class DenyFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(Response.Status.FORBIDDEN).build());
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

    /**
     * Sub-resource beans, one per locator so that no path configures the method another path reaches: a bean secured
     * at class level only, as {@code @RequestScoped @RolesAllowed("admin")} is, and a bean whose class carries a name
     * binding. Each one with its client proxy, named as Vauban names one: final, its overrides carry no annotation.
     */
    @SecretClass
    public static class AdminByObject {
        @GET @Path("users") public String users() { return "users"; }
    }

    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static final class AdminByObject_ClientProxy extends AdminByObject {
        @Override public String users() { return super.users(); }
    }

    @SecretClass
    public static class AdminByType {
        @GET @Path("users") public String users() { return "users"; }
    }

    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static final class AdminByType_ClientProxy extends AdminByType {
        @Override public String users() { return super.users(); }
    }

    @Audited
    public static class AuditedByObject {
        @GET @Path("users") public String users() { return "users"; }
    }

    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static final class AuditedByObject_ClientProxy extends AuditedByObject {
        @Override public String users() { return super.users(); }
    }

    @Audited
    public static class AuditedByType {
        @GET @Path("users") public String users() { return "users"; }
    }

    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static final class AuditedByType_ClientProxy extends AuditedByType {
        @Override public String users() { return super.users(); }
    }

    /** A sub-resource bean without any annotation at class level. */
    public static class OpenOps {
        @GET @Path("users") public String users() { return "users"; }
    }

    @SuppressWarnings("java:S101") // the name of a generated class is the point of the test
    public static final class OpenOps_ClientProxy extends OpenOps {
        @Override public String users() { return super.users(); }
    }

    @Path("api")
    public static class Root {
        @Path("admin-object")
        public Object adminObject() {
            return new AdminByObject_ClientProxy();
        }

        @Path("admin-typed")
        public AdminByType adminTyped() {
            return new AdminByType_ClientProxy();
        }

        @Path("audited-object")
        public Object auditedObject() {
            return new AuditedByObject_ClientProxy();
        }

        @Path("audited-typed")
        public AuditedByType auditedTyped() {
            return new AuditedByType_ClientProxy();
        }

        @Path("open-object")
        public Object openObject() {
            return new OpenOps_ClientProxy();
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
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
    @ValueSource(strings = {"/api/admin-object/users", "/api/admin-typed/users"})
    void aClassLevelAnnotationBehindAClientProxyStillDenies(String path) {
        InMemoryExchange ex = get(path);
        assertEquals(403, ex.status(), ex::responseText);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/audited-object/users", "/api/audited-typed/users"})
    void aClassLevelNameBindingBehindAClientProxyStillBindsItsFilters(String path) {
        InMemoryExchange ex = get(path);
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals("yes", ex.responseHeader("X-Audited"));
    }

    @Test
    void aClassWithoutTheAnnotationStaysOpenAndUnbound() {
        InMemoryExchange ex = get("/api/open-object/users");
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals("users", ex.responseText());
        assertNull(ex.responseHeader("X-Audited"));
    }
}
