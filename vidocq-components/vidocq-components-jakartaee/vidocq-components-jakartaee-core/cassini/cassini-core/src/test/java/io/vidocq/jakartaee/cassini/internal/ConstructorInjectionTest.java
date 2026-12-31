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
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Providers;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The constructor the stack makes a root resource and a provider with (Jakarta REST 4.0 §3.1.2, §4.1.3): of the public
 * constructors whose every parameter it can supply, the one with the most parameters. A root resource constructor takes
 * {@code @Context}, {@code @HeaderParam}, {@code @CookieParam}, {@code @MatrixParam}, {@code @QueryParam} and
 * {@code @PathParam} parameters of the request that makes it; a provider constructor takes {@code @Context} parameters,
 * the deployment's values, and values that resolve the request being processed when a provider method uses them. The
 * builder made both with their constructor without arguments alone: a resource got the wrong constructor, and a
 * provider without one stopped the build (BUG-20261218-04).
 */
class ConstructorInjectionTest {

    private static final String TEXT = MediaType.TEXT_PLAIN;
    private static final String PROBE = "X-Probe";
    private static final String PROPERTY = "probe";

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    // ---------------------------------------------------------------- resources

    /** A constructor without arguments, wider public ones, and a still wider protected one. */
    @Path("widest")
    public static class Widest {
        private final String chosen;

        public Widest() {
            this.chosen = "none";
        }

        public Widest(@QueryParam("q") String q) {
            this.chosen = "query " + q;
        }

        public Widest(@QueryParam("q") String q, @Context HttpHeaders headers) {
            this.chosen = "query " + q + ", header " + headers.getHeaderString(PROBE);
        }

        protected Widest(@QueryParam("q") String q, @Context HttpHeaders headers, @Context UriInfo uri) {
            this.chosen = "protected " + q + ", " + headers.getHeaderString(PROBE) + ", " + uri.getPath();
        }

        @GET
        @Produces(TEXT)
        public String get() {
            return chosen;
        }
    }

    /** No constructor without arguments: one parameter of each source §3.1.2 names. */
    @Path("sources/{id}")
    public static class EverySource {
        private final String values;

        public EverySource(@PathParam("id") String id, @QueryParam("q") String q, @HeaderParam(PROBE) String header,
                           @CookieParam("c") String cookie, @MatrixParam("m") String matrix,
                           @Context UriInfo uri) {
            this.values = String.join(",", id.split(";", 2)[0], q, header, cookie, matrix,
                    uri.getPathSegments().get(0).getPath());
        }

        @GET
        @Produces(TEXT)
        public String get() {
            return values;
        }
    }

    /** A wider constructor whose parameter carries no annotation: the stack cannot supply it. */
    @Path("unannotated")
    public static class Unannotated {
        private final String chosen;

        public Unannotated() {
            this.chosen = "none";
        }

        public Unannotated(String notInjectable) {
            this.chosen = "unannotated " + notInjectable;
        }

        @GET
        @Produces(TEXT)
        public String get() {
            return chosen;
        }
    }

    // ---------------------------------------------------------------- providers

    public static final class ProbeException extends RuntimeException {
        public ProbeException() {
            super("probe");
        }
    }

    @Path("fail")
    public static class Failing {
        @GET
        public String get() {
            throw new ProbeException();
        }
    }

    /** No constructor without arguments; its widest public one takes the headers and the application. */
    public static class ContextMapper implements ExceptionMapper<ProbeException> {
        private final HttpHeaders headers;
        private final Application application;
        private final String chosen;

        public ContextMapper(@Context HttpHeaders headers) {
            this.headers = headers;
            this.application = null;
            this.chosen = "headers";
        }

        public ContextMapper(@Context HttpHeaders headers, @Context Application application) {
            this.headers = headers;
            this.application = application;
            this.chosen = "headers and application";
        }

        protected ContextMapper(@Context HttpHeaders headers, @Context Application application,
                                @Context Providers providers) {
            this.headers = headers;
            this.application = application;
            this.chosen = "protected " + providers;
        }

        @Override
        public Response toResponse(ProbeException exception) {
            return Response.status(418)
                    .entity(chosen + "; " + headers.getHeaderString(PROBE) + "; "
                            + application.getProperties().get(PROPERTY))
                    .type(TEXT)
                    .build();
        }
    }

    /** The deployment's providers and configuration, through its constructor. */
    public static class DeploymentFilter implements ContainerResponseFilter {
        private final Providers providers;
        private final Configuration configuration;

        public DeploymentFilter(@Context Providers providers, @Context Configuration configuration) {
            this.providers = providers;
            this.configuration = configuration;
        }

        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            boolean writes = providers.getMessageBodyWriter(String.class, String.class, new Annotation[0],
                    MediaType.TEXT_PLAIN_TYPE) != null;
            response.getHeaders().putSingle("X-Deployment", configuration.getRuntimeType() + " " + writes);
        }
    }

    /** A constructor whose parameter the stack cannot supply, and none without arguments. */
    public static class Unmakeable implements ContainerResponseFilter {
        public Unmakeable(String notInjectable) {
            // never made
        }

        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            // never runs
        }
    }

    // ------------------------------------------------------------------ helpers

    private static CassiniStack withClasses(Class<?>... classes) {
        Set<Class<?>> listed = Set.of(classes);
        return new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return listed;
            }

            @Override
            public Map<String, Object> getProperties() {
                return Map.of(PROPERTY, "deployment");
            }
        }).build();
    }

    private static InMemoryExchange dispatch(CassiniStack stack, InMemoryExchange exchange) {
        stack.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    private static InMemoryExchange get(CassiniStack stack, String path) {
        return dispatch(stack, InMemoryExchange.get(path));
    }

    // -------------------------------------------------------------------- tests

    @Test
    void aResourceIsMadeWithItsWidestPublicConstructor() {
        InMemoryExchange exchange = dispatch(withClasses(Widest.class),
                InMemoryExchange.get("/widest?q=one").header(PROBE, "two"));
        assertEquals(200, exchange.status());
        assertEquals("query one, header two", exchange.responseText());
    }

    @Test
    void aResourceConstructorTakesEverySourceSection312Names() {
        InMemoryExchange exchange = dispatch(withClasses(EverySource.class),
                InMemoryExchange.get("/sources/7;m=matrix?q=query").header(PROBE, "header")
                        .header("Cookie", "c=cookie"));
        assertEquals(200, exchange.status(), exchange.responseText());
        assertEquals("7,query,header,cookie,matrix,sources", exchange.responseText());
    }

    @Test
    void eachRequestMakesItsResourceWithItsOwnValues() {
        CassiniStack stack = withClasses(Widest.class);
        assertEquals("query a, header 1", dispatch(stack, InMemoryExchange.get("/widest?q=a").header(PROBE, "1"))
                .responseText());
        assertEquals("query b, header 2", dispatch(stack, InMemoryExchange.get("/widest?q=b").header(PROBE, "2"))
                .responseText());
    }

    @Test
    void aConstructorWithAParameterTheStackCannotSupplyIsNotChosen() {
        InMemoryExchange exchange = get(withClasses(Unannotated.class), "/unannotated");
        assertEquals(200, exchange.status());
        assertEquals("none", exchange.responseText());
    }

    @Test
    void aProviderIsMadeWithItsWidestPublicContextConstructor() {
        CassiniStack stack = withClasses(Failing.class, ContextMapper.class);
        InMemoryExchange first = dispatch(stack, InMemoryExchange.get("/fail").header(PROBE, "first"));
        assertEquals(418, first.status());
        assertEquals("headers and application; first; deployment", first.responseText());
        // The headers resolve the request being processed, not the one the provider was made for.
        InMemoryExchange second = dispatch(stack, InMemoryExchange.get("/fail").header(PROBE, "second"));
        assertEquals("headers and application; second; deployment", second.responseText());
    }

    @Test
    void aProviderConstructorGetsTheProvidersAndTheConfigurationOfTheServer() {
        InMemoryExchange exchange = get(withClasses(Widest.class, DeploymentFilter.class), "/widest");
        assertEquals(200, exchange.status());
        assertEquals(RuntimeType.SERVER + " true", exchange.responseHeader("X-Deployment"));
    }

    @Test
    void aProviderWithoutAConstructorTheStackCanUseStopsTheBuild() {
        var failure = assertThrows(IllegalStateException.class, () -> withClasses(Widest.class, Unmakeable.class));
        assertTrue(failure.getMessage().contains(Unmakeable.class.getName()), failure.getMessage());
    }
}
