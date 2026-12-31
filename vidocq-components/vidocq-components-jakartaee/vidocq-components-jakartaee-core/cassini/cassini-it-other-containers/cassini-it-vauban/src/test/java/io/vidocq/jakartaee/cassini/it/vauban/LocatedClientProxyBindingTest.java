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
package io.vidocq.jakartaee.cassini.it.vauban;

import io.vidocq.jakartaee.cassini.cdi.CassiniScopeExtension;
import io.vidocq.jakartaee.cassini.chappe.ChappeHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InterceptorBinding;
import jakarta.interceptor.InvocationContext;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261205-100 with real Vauban objects: a sub-resource locator declared to return an interface returns
 * a CDI bean injected into the root resource. A normal-scoped bean is a real {@code <Bean>_ClientProxy}, a
 * {@code @Dependent} intercepted bean a real {@code <Bean>$$Intercepted}. The implementation carries a marker a
 * {@code DynamicFeature} turns into a 403 and a {@code @NameBinding} the interface does not: both must apply.
 */
class LocatedClientProxyBindingTest {

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Secret {
    }

    @NameBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Audited {
    }

    @InterceptorBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Traced {
    }

    @Traced
    @Interceptor
    @Priority(Interceptor.Priority.APPLICATION)
    public static class TracedInterceptor {
        @AroundInvoke
        public Object around(InvocationContext ctx) throws Exception {
            return ctx.proceed();
        }
    }

    /** Denies the methods that carry {@link Secret}, as a {@code @RolesAllowed} feature does. */
    @Provider
    @ApplicationScoped
    public static class SecretFeature implements DynamicFeature {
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
            request.abortWith(Response.status(403).entity("denied").build());
        }
    }

    @Provider
    @Audited
    @ApplicationScoped
    public static class AuditedResponseFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle("X-Audited", "yes");
        }
    }

    public interface Ops {
        @GET
        @Path("secret")
        String secret();

        @GET
        @Path("audited")
        String audited();
    }

    @RequestScoped
    public static class RequestOps implements Ops {
        @Override
        @Secret
        public String secret() {
            return "request secret ran";
        }

        @Override
        @Audited
        public String audited() {
            return "request audited";
        }
    }

    @ApplicationScoped
    public static class AppOps implements Ops {
        @Override
        @Secret
        public String secret() {
            return "application secret ran";
        }

        @Override
        @Audited
        public String audited() {
            return "application audited";
        }
    }

    @Dependent
    @Traced
    public static class InterceptedOps implements Ops {
        @Override
        @Secret
        public String secret() {
            return "intercepted secret ran";
        }

        @Override
        @Audited
        public String audited() {
            return "intercepted audited";
        }
    }

    @RequestScoped
    @Traced
    public static class RequestInterceptedOps implements Ops {
        @Override
        @Secret
        public String secret() {
            return "request intercepted secret ran";
        }

        @Override
        @Audited
        public String audited() {
            return "request intercepted audited";
        }
    }

    @Path("/vloc")
    @RequestScoped
    public static class Root {
        @Inject
        RequestOps requestOps;
        @Inject
        AppOps appOps;
        @Inject
        InterceptedOps interceptedOps;
        @Inject
        RequestInterceptedOps requestInterceptedOps;

        @Path("req")
        public Ops req() {
            return requestOps;
        }

        @Path("app")
        public Ops app() {
            return appOps;
        }

        @Path("dep-intercepted")
        public Ops depIntercepted() {
            return interceptedOps;
        }

        @Path("req-intercepted")
        public Ops reqIntercepted() {
            return requestInterceptedOps;
        }

        @Path("dyn-req")
        public Object dynamicReq() {
            return requestOps;
        }

        @Path("dyn-dep-intercepted")
        public Object dynamicDepIntercepted() {
            return interceptedOps;
        }

        /** The classes of the objects the locators return, so the test proves they are Vauban's. */
        @GET
        @Path("classes")
        public String classes() {
            return requestOps.getClass().getName() + "\n" + appOps.getClass().getName() + "\n"
                    + interceptedOps.getClass().getName() + "\n" + requestInterceptedOps.getClass().getName();
        }
    }

    private final HttpClient http = HttpClient.newHttpClient();
    private VaubanContainer container;
    private Server server;
    private String base;

    @BeforeEach
    void start() {
        container = VaubanContainer.builder()
                .addBeanClass(CassiniScopeExtension.class)
                .addBeanClass(TracedInterceptor.class)
                .addBeanClass(SecretFeature.class)
                .addBeanClass(AuditedResponseFilter.class)
                .addBeanClass(RequestOps.class)
                .addBeanClass(AppOps.class)
                .addBeanClass(InterceptedOps.class)
                .addBeanClass(RequestInterceptedOps.class)
                .addBeanClass(Root.class)
                .build();
        var stack = CassiniStack.builder().application(new Application() {}).build();
        server = Server.builder().host("127.0.0.1").port(0).handler(new ChappeHttpAdapter(stack.adapter())).build();
        server.start();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
        container.close();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theLocatorsReturnVaubanGeneratedClasses() throws Exception {
        HttpResponse<String> response = get("/vloc/classes");
        assertEquals(200, response.statusCode(), response.body());
        List<String> names = response.body().lines().toList();
        assertAll(
                () -> assertTrue(names.get(0).endsWith("RequestOps_ClientProxy"), names::toString),
                () -> assertTrue(names.get(1).endsWith("AppOps_ClientProxy"), names::toString),
                () -> assertTrue(names.get(2).contains("$$Intercepted"), names::toString),
                () -> assertTrue(names.get(3).endsWith("_ClientProxy"), names::toString));
    }

    /**
     * The bean behind the interface the locator declares: a {@code @RequestScoped} one and an
     * {@code @ApplicationScoped} one (a client proxy), a {@code @Dependent} intercepted one (an intercepted subclass),
     * a {@code @RequestScoped} intercepted one (a client proxy of an intercepted subclass).
     */
    @ParameterizedTest
    @ValueSource(strings = {"req", "app", "dep-intercepted", "req-intercepted"})
    void aClassGeneratedByVaubanDoesNotHideTheImplementation(String bean) throws Exception {
        HttpResponse<String> secret = get("/vloc/" + bean + "/secret");
        HttpResponse<String> audited = get("/vloc/" + bean + "/audited");
        assertAll(
                () -> assertEquals(403, secret.statusCode(), secret.body()),
                () -> assertEquals(200, audited.statusCode(), audited.body()),
                () -> assertEquals("yes", audited.headers().firstValue("X-Audited").orElse(null)));
    }

    @Test
    void aLocatorReturningObjectThroughAClientProxyDoesNotHideTheImplementation() throws Exception {
        HttpResponse<String> secret = get("/vloc/dyn-req/secret");
        HttpResponse<String> audited = get("/vloc/dyn-req/audited");
        HttpResponse<String> intercepted = get("/vloc/dyn-dep-intercepted/secret");
        assertAll(
                () -> assertEquals(403, secret.statusCode(), secret.body()),
                () -> assertEquals("yes", audited.headers().firstValue("X-Audited").orElse(null)),
                () -> assertEquals(403, intercepted.statusCode(), intercepted.body()));
    }
}
