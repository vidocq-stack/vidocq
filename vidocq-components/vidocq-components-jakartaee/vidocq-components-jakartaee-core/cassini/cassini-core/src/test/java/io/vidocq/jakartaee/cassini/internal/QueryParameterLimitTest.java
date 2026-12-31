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
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A query string was split whole, with no bound on its parameters, by every reader of it (the {@code UriInfo}, the
 * {@code @QueryParam} parameters and fields, the filters): each distinct name kept a string, a map entry and a list,
 * many times its size, and any resource accepted it before authentication (vidocq-security-scans#116). A request
 * whose query string holds more than {@value FormDecoder#DEFAULT_MAX_QUERY_PARAMETERS} parameters, unless the system
 * property {@value FormDecoder#MAX_QUERY_PARAMETERS} says otherwise, is now a 414 before anything reads it, as the
 * form body is a 413 past its own bound.
 */
class QueryParameterLimitTest {

    private static final int LIMIT = FormDecoder.DEFAULT_MAX_QUERY_PARAMETERS;
    private static final AtomicInteger PRE_MATCHING = new AtomicInteger();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void resetCounter() {
        PRE_MATCHING.set(0);
    }

    @AfterEach
    void clearProperty() {
        System.clearProperty(FormDecoder.MAX_QUERY_PARAMETERS);
    }

    /** Reads every query parameter before the request is matched, as a logging filter may. */
    @Provider
    @PreMatching
    public static final class QueryReader implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            PRE_MATCHING.incrementAndGet();
            request.getUriInfo().getQueryParameters();
        }
    }

    @Path("q")
    public static class QueryResource {
        @GET
        @Path("param")
        public String param(@QueryParam("q0") String first) {
            return String.valueOf(first);
        }

        @GET
        @Path("encoded")
        public String encoded(@Encoded @QueryParam("q0") String first) {
            return String.valueOf(first);
        }

        @GET
        @Path("all")
        public String all(@Context UriInfo uri) {
            return String.valueOf(uri.getQueryParameters().size());
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(QueryResource.class, QueryReader.class);
        }
    }).build();

    /** {@code q0=v&q1=v&...}: {@code count} distinct parameters. */
    private static String parameters(int count) {
        return IntStream.range(0, count).mapToObj(i -> "q" + i + "=v").collect(Collectors.joining("&"));
    }

    private static InMemoryExchange get(String path, String query) {
        InMemoryExchange exchange = InMemoryExchange.get(path + "?" + query);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @ParameterizedTest
    @ValueSource(strings = {"/q/param", "/q/encoded", "/q/all", "/nowhere"})
    void aQueryWithMoreParametersThanTheLimitIsRefusedBeforeAnythingReadsIt(String path) {
        InMemoryExchange exchange = get(path, parameters(LIMIT + 1));
        assertEquals(414, exchange.status(), exchange::responseText);
        assertEquals(0, PRE_MATCHING.get(), "no filter read the query");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/q/param", "/q/encoded", "/q/all"})
    void aQueryWithAsManyParametersAsTheLimitIsRead(String path) {
        InMemoryExchange exchange = get(path, parameters(LIMIT));
        assertEquals(200, exchange.status(), exchange::responseText);
    }

    @Test
    void theSystemPropertyRaisesTheLimit() {
        System.setProperty(FormDecoder.MAX_QUERY_PARAMETERS, "2000");
        assertEquals("1500", get("/q/all", parameters(1500)).responseText());
    }

    @Test
    void emptyPairsAndRepeatedNamesCountAsTheyAreSent() {
        assertEquals(String.valueOf(LIMIT), get("/q/all", "&&" + parameters(LIMIT) + "&&").responseText());
        String repeated = IntStream.range(0, LIMIT + 1).mapToObj(_ -> "a").collect(Collectors.joining("&"));
        assertEquals(414, get("/q/all", repeated).status());
    }
}
