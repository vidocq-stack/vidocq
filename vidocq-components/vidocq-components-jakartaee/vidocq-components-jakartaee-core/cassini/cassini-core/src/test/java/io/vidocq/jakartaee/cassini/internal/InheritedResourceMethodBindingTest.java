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
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Jakarta REST 4.0 §3.6: a resource method may take its JAX-RS annotations from the interface or superclass method
 * it implements. The request still runs the implementation, so its other annotations bind too: a
 * {@link DynamicFeature} reads them through {@link ResourceInfo#getResourceMethod()}, which names the implementation
 * (§6.5.5), and a name binding on it selects its filters (§6.5.2), as one on the annotated declaration does. Before
 * this, the route kept only the declaration, and a security annotation on the implementation was silently ignored
 * (BUG-20261204-13).
 */
class InheritedResourceMethodBindingTest {

    private static final String AUDITED = "audited";
    private static final String AUDITED_RESPONSE = "X-Audited";
    private static final String YES = "yes";

    /** What the request filters saw, in order. */
    private static final List<String> TRAIL = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void clearTrail() {
        TRAIL.clear();
    }

    // ---------------------------------------------------------------- fixtures

    /** Marks a method that only a DynamicFeature protects, as {@code @RolesAllowed} or {@code @DenyAll} do. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Secret { }

    @NameBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Audited { }

    /** Denies every method whose resource method carries {@link Secret}, the way an authorization feature does. */
    @Provider
    public static final class SecretFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo resourceInfo, FeatureContext context) {
            if (resourceInfo.getResourceMethod().isAnnotationPresent(Secret.class)) {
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

    /** A global request filter that records the class declaring the resource method it was matched for. */
    @Provider
    public static final class ResourceInfoRecorder implements ContainerRequestFilter {
        @Context
        ResourceInfo resourceInfo;

        @Override
        public void filter(ContainerRequestContext request) {
            TRAIL.add(resourceInfo.getResourceMethod().getDeclaringClass().getSimpleName());
        }
    }

    @Provider
    @Audited
    public static final class AuditedRequestFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            TRAIL.add(AUDITED);
        }
    }

    @Provider
    @Audited
    public static final class AuditedResponseFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle(AUDITED_RESPONSE, YES);
        }
    }

    /** The API-first style: the JAX-RS annotations live on the interface. */
    public interface AccountApi {
        @GET @Path("open") String open();
        @GET @Path("secret") String secret();
        @GET @Path("audited") String audited();
        @GET @Path("declared-audited") @Audited String declaredAudited();
    }

    @Path("accounts")
    public static class AccountResource implements AccountApi {
        @Override public String open() { return "open"; }
        @Override @Secret public String secret() { return "secret"; }
        @Override @Audited public String audited() { return AUDITED; }
        @Override public String declaredAudited() { return "declared"; }
    }

    /** The CRUD base class style: the JAX-RS annotations live on an abstract superclass. */
    public abstract static class CrudBase {
        @GET @Path("item") public abstract String item();
    }

    @Path("crud")
    public static class CrudResource extends CrudBase {
        @Override @Secret public String item() { return "item"; }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(AccountResource.class, CrudResource.class, SecretFeature.class,
                    ResourceInfoRecorder.class, AuditedRequestFilter.class, AuditedResponseFilter.class);
        }
    }).build();

    private static InMemoryExchange get(String path) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    // ------------------------------------------------------------------- tests

    @Test
    void aDynamicFeatureSeesTheAnnotationsOfTheMethodImplementingAnInterface() {
        InMemoryExchange ex = get("/accounts/secret");
        assertEquals(403, ex.status(), ex::responseText);
    }

    @Test
    void aDynamicFeatureSeesTheAnnotationsOfTheMethodOverridingASuperclass() {
        InMemoryExchange ex = get("/crud/item");
        assertEquals(403, ex.status(), ex::responseText);
    }

    @Test
    void aMethodWithoutTheAnnotationStaysOpen() {
        InMemoryExchange ex = get("/accounts/open");
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals("open", ex.responseText());
    }

    @Test
    void resourceInfoNamesTheImplementationThatTheRequestRuns() {
        InMemoryExchange ex = get("/accounts/open");
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals(List.of(AccountResource.class.getSimpleName()), List.copyOf(TRAIL));
    }

    @Test
    void aNameBindingOnTheImplementingMethodBindsItsFilters() {
        InMemoryExchange ex = get("/accounts/audited");
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals(Set.of(AccountResource.class.getSimpleName(), AUDITED), Set.copyOf(TRAIL), "both filters ran (same priority: no order)");
        assertEquals(YES, ex.responseHeader(AUDITED_RESPONSE));
    }

    @Test
    void aNameBindingOnTheAnnotatedDeclarationStillBindsItsFilters() {
        InMemoryExchange ex = get("/accounts/declared-audited");
        assertEquals(200, ex.status(), ex::responseText);
        assertEquals(Set.of(AccountResource.class.getSimpleName(), AUDITED), Set.copyOf(TRAIL), "both filters ran (same priority: no order)");
        assertEquals(YES, ex.responseHeader(AUDITED_RESPONSE));
    }

    @Test
    void anUnboundMethodRunsNoBoundFilter() {
        InMemoryExchange ex = get("/accounts/open");
        assertNull(ex.responseHeader(AUDITED_RESPONSE));
    }
}
