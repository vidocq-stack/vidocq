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
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 9110 §9.1: a method name is case-sensitive. Cassini matched it regardless of case, so {@code delete} ran the
 * {@code @DELETE} method while a servlet container's security constraint on {@code DELETE}, or a filter comparing the
 * method, let it through as another method (vidocq-security-scans#125, scan finding {@code 20261203-F22}). A method is
 * now matched exactly: {@code delete} finds no route and gets a 405 that names the methods of the path, and only
 * {@code HEAD} and {@code OPTIONS} get their automatic answers.
 */
class MethodCaseRoutingTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Path("items")
    public static class Items {
        @GET
        @Path("{id}")
        public String get(@PathParam("id") String id) {
            return "item " + id;
        }

        @DELETE
        @Path("{id}")
        public String delete(@PathParam("id") String id) {
            return "deleted " + id;
        }

        @POST
        @Path("{id}")
        public String post(@PathParam("id") String id) {
            return "posted " + id;
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Items.class);
        }
    }).build();

    private static InMemoryExchange send(String method, String path) {
        InMemoryExchange exchange = InMemoryExchange.request(method, path, null, null);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "Delete", "post", "get", "head", "options", "dELETE"})
    void aMethodInAnotherCaseIsNoMethodOfThePath(String method) {
        InMemoryExchange exchange = send(method, "/items/42");
        assertEquals(405, exchange.status(), () -> method + " answered " + exchange.responseText());
        String allow = exchange.responseHeader("Allow");
        assertNotNull(allow, "the 405 names the methods of the path");
        assertTrue(allow.contains("DELETE"), allow);
    }

    @Test
    void theRouterMatchesAMethodExactly() {
        UriRouter router = new UriRouter(RouteRegistry.discover(Items.class));
        assertTrue(router.matchAll("delete", "/items/42").isEmpty());
        assertTrue(router.matchAll("head", "/items/42").isEmpty(), "no GET fallback for a lower-case head");
        assertEquals(1, router.matchAll("DELETE", "/items/42").size());
        assertEquals(1, router.matchAll("HEAD", "/items/42").size(), "HEAD falls back on GET (§3.3.5)");
    }

    @Test
    void theMethodsAsSentStillWork() {
        assertEquals("deleted 42", send("DELETE", "/items/42").responseText());
        assertEquals("posted 42", send("POST", "/items/42").responseText());
        InMemoryExchange head = send("HEAD", "/items/42");
        assertEquals(200, head.status());
        assertEquals("", head.responseText(), "HEAD on a @GET method answers without the body");
        InMemoryExchange options = send("OPTIONS", "/items/42");
        assertEquals(200, options.status(), "the automatic OPTIONS answer (§3.3.5)");
        assertTrue(options.responseHeader("Allow").contains("GET"), options.responseHeader("Allow"));
    }
}
