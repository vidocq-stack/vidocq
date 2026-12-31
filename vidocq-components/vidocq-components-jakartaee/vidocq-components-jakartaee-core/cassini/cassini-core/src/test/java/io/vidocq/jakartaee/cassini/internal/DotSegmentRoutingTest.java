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
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 3986 §3.3, §5.2.4: a servlet container, a reverse proxy or a gateway in front of Cassini resolves the dot
 * segments of a request path, percent-encoded ones included, and those that carry parameters (Servlet 6.0 §3.5.2),
 * before it maps the request and decides on its security constraints. Cassini routed the raw path, where a template
 * variable matches {@code ..}: {@code /admin/../users/42} was admitted as {@code /users/42} and ran the method of
 * {@code admin/{tenant}/users/{id}} with {@code tenant=".."} (vidocq-security-scans#124, scan finding
 * {@code 20261203-F17}). A path with a dot segment is now refused with 400 before any route is tried.
 */
class DotSegmentRoutingTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Path("admin")
    public static class Admin {
        @GET
        @Path("{tenant}/users/{id}")
        public String user(@PathParam("tenant") String tenant, @PathParam("id") String id) {
            return "admin " + tenant + " " + id;
        }
    }

    @Path("users")
    public static class Users {
        @GET
        @Path("{id}")
        public String user(@PathParam("id") String id) {
            return "user " + id;
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl()
            .application(new Application() {
                @Override
                public Set<Class<?>> getClasses() {
                    return Set.of(Admin.class, Users.class);
                }
            }).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/admin/../users/42",
            "/admin/%2e%2e/users/42",
            "/admin/%2E%2E/users/42",
            "/admin/.%2e/users/42",
            "/admin/..;x=1/users/42",
            "/admin/./users/42",
            "/admin/%2e/users/42",
            "/admin/.;x/users/42",
            "/admin/t/users/..",
            "/../admin/t/users/42",
            "/admin/%2e%2e%2Fusers/users/42",
            "/admin/x%2f..%2Fusers/users/42",
            "/admin/..%5Cx/users/42"})
    void aPathWithADotSegmentIsRefusedBeforeAnyRoute(String path) {
        InMemoryExchange exchange = send(InMemoryExchange.get(path));
        assertEquals(400, exchange.status(), () -> path + " answered " + exchange.responseText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"..a", "a..", "...", ".a", "a.b", "%2e%2e%2e"})
    void aSegmentThatOnlyHoldsDotsIsServed(String tenant) {
        InMemoryExchange exchange = send(InMemoryExchange.get("/admin/" + tenant + "/users/42"));
        assertEquals(200, exchange.status(), exchange::responseText);
    }

    @Test
    void aPlainPathIsServed() {
        assertEquals("admin acme 42", send(InMemoryExchange.get("/admin/acme/users/42")).responseText());
        assertEquals("user 42", send(InMemoryExchange.get("/users/42")).responseText());
        assertEquals("user a/b", send(InMemoryExchange.get("/users/a%2Fb")).responseText(),
                "an encoded slash between other characters");
    }

    /** A backslash is no URI character, but a transport may pass it on, and some servers treat it as a slash. */
    @Test
    void aBackslashCutsSegmentsToo() {
        assertTrue(DotSegments.in("/admin/..\\x/users/42"));
        assertTrue(DotSegments.in("/admin/x\\../users/42"));
        assertFalse(DotSegments.in("/admin/x\\y/users/42"));
    }
}
