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
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cookie as it leaves a resource (vidocq-security-scans#129, scan findings {@code 20261203-F14} and {@code F34}): its
 * {@code SameSite} reaches the {@code Set-Cookie} header, and a value that would add attributes gives a {@code 500}
 * with no {@code Set-Cookie} at all.
 */
class SetCookieResponseTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Path("login")
    public static class Login {
        @GET
        public Response login(@QueryParam("user") String user) {
            return Response.ok("ok").cookie(new NewCookie.Builder("user").value(user).path("/")
                    .sameSite(NewCookie.SameSite.STRICT).httpOnly(true).build()).build();
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Login.class);
        }
    }).build();

    private static InMemoryExchange get(String path) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void sameSiteReachesTheSetCookieHeader() {
        InMemoryExchange exchange = get("/login?user=alice");
        assertEquals(200, exchange.status());
        String setCookie = exchange.responseHeader("Set-Cookie");
        assertTrue(setCookie.startsWith("user=alice;"), setCookie);
        assertTrue(setCookie.contains(";SameSite=Strict"), setCookie);
    }

    @Test
    void aValueThatWouldAddAttributesIsNeverWritten() {
        InMemoryExchange exchange = get("/login?user=x%3BDomain%3Devil.example");
        assertEquals(500, exchange.status());
        assertNull(exchange.responseHeader("Set-Cookie"));
    }
}
