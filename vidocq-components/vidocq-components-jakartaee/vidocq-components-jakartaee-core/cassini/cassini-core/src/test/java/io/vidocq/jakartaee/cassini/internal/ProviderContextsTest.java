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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.core.Variant;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shared {@code @Context} values of a provider ({@link ProviderContexts}, Jakarta REST 4.0 §9.1): one object per
 * type for the whole application, each answering as the value of the request being processed does, and failing
 * outside a request rather than answering for another.
 */
class ProviderContextsTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Path("things")
    public static class Things {
        @GET
        @Path("{id}")
        public String get(@PathParam("id") String id) {
            return id;
        }
    }

    private static MatchResult match() throws NoSuchMethodException {
        var method = Things.class.getMethod("get", String.class);
        var route = new ResourceMethod(Things.class, method, "GET", UriTemplate.compile("/things/{id}"),
                Set.of(), Set.of());
        return new MatchResult(route, Map.of("id", List.of("42")));
    }

    private static InMemoryExchange exchange() {
        return InMemoryExchange.get("/things/42?q=a")
                .header("Accept", "text/plain")
                .header("Accept-Language", "fr")
                .header("Content-Language", "fr")
                .header("Cookie", "c=v")
                .header("If-None-Match", "\"x\"")
                .header("X-Multi", "a,b");
    }

    /** Runs {@code body} as the request {@code exchange} matched as {@code match}. */
    private static void inRequest(MatchResult match, InMemoryExchange exchange, Runnable body) {
        RequestScope.call(() -> {
            Invoker.publishCurrent(match, exchange);
            body.run();
            return null;
        });
    }

    private static <T> T shared(Class<T> type) {
        return type.cast(ProviderContexts.forProvider(type, null, null));
    }

    private static <T> T direct(Class<T> type, MatchResult match, InMemoryExchange exchange) {
        return type.cast(FieldInjector.resolveContext(type, match, exchange));
    }

    @Test
    void theValuesThatDependOnTheRequestAreOneObjectForTheWholeApplication() throws Exception {
        for (Class<?> type : List.of(ResourceInfo.class, HttpHeaders.class, UriInfo.class, Request.class,
                SecurityContext.class, ResourceContext.class, ContainerRequestContext.class)) {
            var exchange = exchange();
            assertSame(ProviderContexts.forProvider(type, match(), exchange),
                    ProviderContexts.forProvider(type, match(), InMemoryExchange.get("/other")), type::getName);
        }
    }

    @Test
    void theValuesThatDoNotDependOnTheRequestAreThoseOfTheRequest() throws Exception {
        assertTrue(ProviderContexts.forProvider(Application.class, match(), exchange()) instanceof Application);
    }

    @Test
    void resourceInfoAnswersForTheCurrentRequest() throws Exception {
        var match = match();
        inRequest(match, exchange(), () -> {
            ResourceInfo info = shared(ResourceInfo.class);
            assertEquals(match.method().implementationMethod(), info.getResourceMethod());
            assertEquals(Things.class, info.getResourceClass());
        });
        inRequest(null, exchange(), () -> {
            assertNull(shared(ResourceInfo.class).getResourceMethod(), "no resource method matched (§6.7.1)");
            assertNull(shared(ResourceInfo.class).getResourceClass());
        });
    }

    @Test
    void httpHeadersAnswerForTheCurrentRequest() throws Exception {
        var match = match();
        var exchange = exchange();
        inRequest(match, exchange, () -> {
            HttpHeaders shared = shared(HttpHeaders.class);
            HttpHeaders direct = direct(HttpHeaders.class, match, exchange);
            assertEquals(direct.getRequestHeader("Accept"), shared.getRequestHeader("Accept"));
            assertEquals(direct.getHeaderString("X-Multi"), shared.getHeaderString("X-Multi"));
            assertTrue(shared.containsHeaderString("X-Multi", ",", "b"::equals));
            assertTrue(shared.containsHeaderString("Accept", "text/plain"::equals));
            assertEquals(direct.getRequestHeaders(), shared.getRequestHeaders());
            assertEquals(direct.getAcceptableMediaTypes(), shared.getAcceptableMediaTypes());
            assertEquals(direct.getAcceptableLanguages(), shared.getAcceptableLanguages());
            assertEquals(direct.getMediaType(), shared.getMediaType());
            assertEquals(direct.getLanguage(), shared.getLanguage());
            assertEquals(direct.getCookies(), shared.getCookies());
            assertEquals(direct.getDate(), shared.getDate());
            assertEquals(direct.getLength(), shared.getLength());
        });
    }

    @Test
    void uriInfoAnswersForTheCurrentRequest() throws Exception {
        var match = match();
        var exchange = exchange();
        inRequest(match, exchange, () -> {
            UriInfo shared = shared(UriInfo.class);
            UriInfo direct = direct(UriInfo.class, match, exchange);
            assertEquals(direct.getPath(), shared.getPath());
            assertEquals(direct.getPath(false), shared.getPath(false));
            assertEquals(direct.getPathSegments().size(), shared.getPathSegments().size());
            assertEquals(direct.getPathSegments(false).size(), shared.getPathSegments(false).size());
            assertEquals(direct.getRequestUri(), shared.getRequestUri());
            assertEquals(direct.getRequestUriBuilder().build(), shared.getRequestUriBuilder().build());
            assertEquals(direct.getAbsolutePath(), shared.getAbsolutePath());
            assertEquals(direct.getAbsolutePathBuilder().build(), shared.getAbsolutePathBuilder().build());
            assertEquals(direct.getBaseUri(), shared.getBaseUri());
            assertEquals(direct.getBaseUriBuilder().build(), shared.getBaseUriBuilder().build());
            assertEquals(direct.getPathParameters(), shared.getPathParameters());
            assertEquals(direct.getPathParameters(false), shared.getPathParameters(false));
            assertEquals(direct.getQueryParameters(), shared.getQueryParameters());
            assertEquals(direct.getQueryParameters(false), shared.getQueryParameters(false));
            assertEquals(direct.getMatchedURIs(), shared.getMatchedURIs());
            assertEquals(direct.getMatchedURIs(false), shared.getMatchedURIs(false));
            assertEquals(direct.getMatchedResourceTemplate(), shared.getMatchedResourceTemplate());
            assertEquals(direct.getMatchedResources(), shared.getMatchedResources());
            assertEquals(direct.resolve(URI.create("a")), shared.resolve(URI.create("a")));
            assertEquals(direct.relativize(URI.create("/things/1")), shared.relativize(URI.create("/things/1")));
        });
    }

    @Test
    @SuppressWarnings("JavaUtilDate") // Request.evaluatePreconditions takes a java.util.Date
    void requestAnswersForTheCurrentRequest() throws Exception {
        var match = match();
        var exchange = exchange();
        inRequest(match, exchange, () -> {
            Request shared = shared(Request.class);
            Request direct = direct(Request.class, match, exchange);
            assertEquals(direct.getMethod(), shared.getMethod());
            var variants = Variant.mediaTypes(MediaType.TEXT_PLAIN_TYPE).build();
            assertEquals(direct.selectVariant(variants), shared.selectVariant(variants));
            var tag = new EntityTag("x");
            assertEquals(status(direct.evaluatePreconditions(tag)), status(shared.evaluatePreconditions(tag)));
            var date = new Date(0);
            assertEquals(status(direct.evaluatePreconditions(date)), status(shared.evaluatePreconditions(date)));
            assertEquals(status(direct.evaluatePreconditions(date, tag)),
                    status(shared.evaluatePreconditions(date, tag)));
            assertEquals(status(direct.evaluatePreconditions()), status(shared.evaluatePreconditions()));
        });
    }

    private static Integer status(jakarta.ws.rs.core.Response.ResponseBuilder builder) {
        return builder == null ? null : builder.build().getStatus();
    }

    @Test
    void securityContextAnswersForTheCurrentRequest() throws Exception {
        var match = match();
        var exchange = exchange();
        inRequest(match, exchange, () -> {
            SecurityContext shared = shared(SecurityContext.class);
            SecurityContext direct = direct(SecurityContext.class, match, exchange);
            assertEquals(direct.getUserPrincipal(), shared.getUserPrincipal());
            assertEquals(direct.isUserInRole("admin"), shared.isUserInRole("admin"));
            assertEquals(direct.isSecure(), shared.isSecure());
            assertEquals(direct.getAuthenticationScheme(), shared.getAuthenticationScheme());
        });
    }

    @Test
    void resourceContextAnswersForTheCurrentRequest() throws Exception {
        inRequest(match(), exchange(), () -> {
            ResourceContext shared = shared(ResourceContext.class);
            assertNotNull(shared.getResource(Things.class));
            var things = new Things();
            assertSame(things, shared.initResource(things));
        });
    }

    @Test
    void requestContextAnswersForTheCurrentRequest() throws Exception {
        var match = match();
        var exchange = exchange();
        inRequest(match, exchange, () -> {
            ContainerRequestContext shared = shared(ContainerRequestContext.class);
            ContainerRequestContext direct = direct(ContainerRequestContext.class, match, exchange);
            assertEquals("GET", shared.getMethod());
            assertEquals(direct.getMethod(), shared.getMethod());
            assertEquals(direct.getHeaders(), shared.getHeaders());
            assertEquals("a,b", shared.getHeaderString("X-Multi"));
            assertTrue(shared.containsHeaderString("X-Multi", ",", "b"::equals));
            assertTrue(shared.containsHeaderString("Accept", "text/plain"::equals));
            assertEquals(direct.getDate(), shared.getDate());
            assertEquals(direct.getLanguage(), shared.getLanguage());
            assertEquals(direct.getLength(), shared.getLength());
            assertEquals(direct.getMediaType(), shared.getMediaType());
            assertEquals(direct.getAcceptableMediaTypes(), shared.getAcceptableMediaTypes());
            assertEquals(direct.getAcceptableLanguages(), shared.getAcceptableLanguages());
            assertEquals(direct.getCookies(), shared.getCookies());
            assertEquals(direct.hasEntity(), shared.hasEntity());
            assertNotNull(shared.getEntityStream());
            assertEquals(direct.getUriInfo().getPath(), shared.getUriInfo().getPath());
            assertEquals(direct.getRequest().getMethod(), shared.getRequest().getMethod());
            assertEquals(direct.getSecurityContext().isSecure(), shared.getSecurityContext().isSecure());
        });
    }

    @Test
    void requestContextPropertiesAreThoseOfTheCurrentRequest() throws Exception {
        var exchange = exchange();
        inRequest(match(), exchange, () -> {
            ContainerRequestContext shared = shared(ContainerRequestContext.class);
            shared.setProperty("answer", 42);
            assertEquals(42, shared.getProperty("answer"));
            assertTrue(shared.getPropertyNames().contains("answer"));
            shared.removeProperty("answer");
            assertNull(shared.getProperty("answer"));
        });
    }

    @Test
    void requestContextOfASharedObjectRefusesWhatWouldChangeTheRequest() throws Exception {
        inRequest(match(), exchange(), () -> {
            ContainerRequestContext shared = shared(ContainerRequestContext.class);
            var uri = URI.create("/things/1");
            var calls = Map.<String, Runnable>of(
                    "setRequestUri", () -> shared.setRequestUri(uri),
                    "setMethod", () -> shared.setMethod("POST"),
                    "setEntityStream", () -> shared.setEntityStream(java.io.InputStream.nullInputStream()),
                    "setSecurityContext", () -> shared.setSecurityContext(null),
                    "abortWith", () -> shared.abortWith(Response.ok().build()));
            calls.forEach((name, call) -> {
                var failure = assertThrows(UnsupportedOperationException.class, call::run, name);
                assertTrue(failure.getMessage().startsWith(name), failure.getMessage());
            });
            assertThrows(UnsupportedOperationException.class, () -> shared.setRequestUri(uri, uri));
            assertEquals("GET", shared.getMethod(), "the refused call changed nothing");
        });
    }

    @Test
    void aRequestContextUsedOutsideARequestFails() {
        var request = sharedByAResource(ContainerRequestContext.class);
        assertThrows(IllegalStateException.class, request::getMethod);
    }

    private static <T> T sharedByAResource(Class<T> type) {
        return type.cast(ProviderContexts.forHolder(ProviderContexts.Holder.RESOURCE, type, null, null));
    }

    /**
     * A shared resource answers for the resource method being processed: the request's match, not what the last
     * provider was injected for, a pre-matching filter with no match for instance (§6.7.1).
     */
    @Test
    void theValuesOfASharedResourceAnswerForTheMatchedRequest() throws Exception {
        var match = match();
        var exchange = exchange();
        inRequest(match, exchange, () -> {
            var scope = RequestScope.current();
            scope.providerMatch = null;
            scope.providerRequest = InMemoryExchange.get("/elsewhere").header("X-Multi", "c");
            assertEquals(Things.class, sharedByAResource(ResourceInfo.class).getResourceClass());
            assertEquals(match.method().implementationMethod(), sharedByAResource(ResourceInfo.class).getResourceMethod());
            assertEquals("a,b", sharedByAResource(HttpHeaders.class).getHeaderString("X-Multi"));
            assertEquals(direct(UriInfo.class, match, exchange).getPath(), sharedByAResource(UriInfo.class).getPath());
            assertNull(shared(ResourceInfo.class).getResourceClass(), "the provider answers for its own injection");
        });
    }

    @Test
    void aSharedResourceHasItsOwnValues() throws Exception {
        for (Class<?> type : List.of(ResourceInfo.class, HttpHeaders.class, UriInfo.class, Request.class,
                SecurityContext.class, ResourceContext.class, ContainerRequestContext.class)) {
            assertNotSame(shared(type), sharedByAResource(type), type::getName);
            assertSame(sharedByAResource(type), ProviderContexts.forHolder(ProviderContexts.Holder.RESOURCE, type,
                    match(), exchange()), type::getName);
        }
    }

    @Test
    void aValueOfASharedResourceUsedOutsideARequestFails() {
        var headers = sharedByAResource(HttpHeaders.class);
        var failure = assertThrows(IllegalStateException.class, () -> headers.getHeaderString("X-Multi"));
        assertTrue(failure.getMessage().contains("shared resource"), failure.getMessage());
    }

    @Test
    void aValueUsedOutsideARequestFailsRatherThanAnswerForAnother() {
        var info = shared(ResourceInfo.class);
        var failure = assertThrows(IllegalStateException.class, info::getResourceMethod);
        assertTrue(failure.getMessage().contains("ResourceInfo"), failure.getMessage());
    }
}
