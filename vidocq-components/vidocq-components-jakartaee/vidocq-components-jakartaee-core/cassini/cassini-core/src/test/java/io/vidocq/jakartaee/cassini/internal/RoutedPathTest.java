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
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code UriInfo.getPath()} and {@code getPathSegments()} give the path the request is routed on, to the resource and
 * to every filter, and the path a request is routed on does not depend on whether a pre-matching filter is registered
 * (vidocq-security-scans#112). A transport may route a request on another path than the one of its URI: Chappe routes
 * {@code OPTIONS *} on {@code *} while its URI has an empty path, and a Chappe mount that strips its prefix hands the
 * path without its trailing {@code /}. A filter that decided on the path of the URI could disagree with the router.
 */
class RoutedPathTest {

    private static final String TEXT = MediaType.TEXT_PLAIN;
    private static final String PRE = "routed.pre";
    private static final String POST = "routed.post";
    private static final String SEEN_PRE = "X-Seen-Pre";
    private static final String SEEN_POST = "X-Seen-Post";

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    // ---------------------------------------------------------------- fixtures

    /** The path, raw path and segments a {@link UriInfo} gives. */
    static String describe(UriInfo uri) {
        return uri.getPath() + " | " + uri.getPath(false) + " | "
                + uri.getPathSegments().stream().map(PathSegment::getPath).collect(Collectors.joining(","));
    }

    @Provider
    @PreMatching
    public static final class PreMatchingRecorder implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.setProperty(PRE, describe(request.getUriInfo()));
        }
    }

    @Provider
    public static final class PostMatchingRecorder implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.setProperty(POST, describe(request.getUriInfo()));
        }
    }

    /** Hands what the request filters saw back in the response headers. */
    @Provider
    public static final class Reporter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            if (request.getProperty(PRE) != null) response.getHeaders().putSingle(SEEN_PRE, request.getProperty(PRE));
            if (request.getProperty(POST) != null) response.getHeaders().putSingle(SEEN_POST, request.getProperty(POST));
        }
    }

    @Path("files/{name}")
    public static class Files {
        @GET
        @Produces(TEXT)
        public String get(@Context UriInfo uri) {
            return describe(uri);
        }
    }

    @Path("/")
    public static class Root {
        @OPTIONS
        @Produces(TEXT)
        public String options() {
            return "root";
        }
    }

    private static CassiniStack stack(Class<?>... providers) {
        Set<Class<?>> classes = new java.util.HashSet<>(Set.of(Files.class, Root.class, Reporter.class));
        classes.addAll(Set.of(providers));
        return new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return classes;
            }
        }).build();
    }

    private static final CassiniStack FILTERED = stack(PreMatchingRecorder.class, PostMatchingRecorder.class);
    private static final CassiniStack BARE = stack();

    private static InMemoryExchange send(CassiniStack stack, InMemoryExchange exchange) {
        stack.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    // ------------------------------------------------------------------- tests

    /** A mount that strips {@code /api} routes {@code /api/files/a%20b/} on {@code /files/a%20b}. */
    @Test
    void theResourceAndEveryFilterSeeThePathTheRequestIsRoutedOn() {
        var exchange = send(FILTERED,
                InMemoryExchange.get("/api/files/a%20b/").contextPath("/api").routedOn("/files/a%20b"));
        String routed = "files/a b | files/a%20b | files,a b";
        assertEquals(200, exchange.status());
        assertEquals(routed, exchange.responseText(), "the resource");
        assertEquals(routed, exchange.responseHeader(SEEN_PRE), "a pre-matching filter");
        assertEquals(routed, exchange.responseHeader(SEEN_POST), "a post-matching filter");
    }

    /** {@code OPTIONS *}: the URI has an empty path, the request is routed on {@code *}. */
    @Test
    void aPreMatchingFilterDoesNotChangeThePathTheRequestIsRoutedOn() {
        var bare = send(BARE, InMemoryExchange.request("OPTIONS", "", null, null).routedOn("*"));
        var filtered = send(FILTERED, InMemoryExchange.request("OPTIONS", "", null, null).routedOn("*"));
        assertEquals(bare.status(), filtered.status());
        assertEquals(bare.responseText(), filtered.responseText());
        assertEquals("* | * | *", filtered.responseHeader(SEEN_PRE), "a pre-matching filter");
    }

    /** A request routed on the path of its URI: the {@code UriInfo} of a filter, as before. */
    @Test
    void aRequestRoutedOnThePathOfItsUriKeepsItsPath() {
        var exchange = send(FILTERED, InMemoryExchange.get("/api/files/a%2Fb").contextPath("/api"));
        String routed = "files/a/b | files/a%2Fb | files,a/b";
        assertEquals(routed, exchange.responseText(), "the resource");
        assertEquals(routed, exchange.responseHeader(SEEN_PRE), "a pre-matching filter");
        assertEquals(routed, exchange.responseHeader(SEEN_POST), "a post-matching filter");
        var root = send(FILTERED, InMemoryExchange.get("/api").contextPath("/api"));
        assertEquals(" |  | ", root.responseHeader(SEEN_PRE), "the context path alone");
    }
}
