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
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cassini writes the {@code toString()} of an entity no writer handles, as a last resort. That text is not markup: it
 * is sent as {@code text/plain}, never under the media type the client's {@code Accept} header chose, which a browser
 * sends as {@code text/html} and reads as a page when the method has no {@code @Produces}.
 */
class FallbackWriterMediaTypeTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** What a resource method returns when no writer knows the type: its text carries what a user stored. */
    public static final class Comment {
        @Override
        public String toString() {
            return "<img src=x onerror=alert(1)>";
        }
    }

    @Path("comments")
    public static class Comments {
        @GET
        public Comment one() {
            return new Comment();
        }

        @GET
        @Path("text")
        public String text() {
            return "<b>a string keeps what the client asked</b>";
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Comments.class);
        }
    }).build();

    private static InMemoryExchange get(String path, String accept) {
        InMemoryExchange exchange = InMemoryExchange.get(path).header("Accept", accept);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void theToStringOfAnEntityIsPlainTextWhateverTheClientAccepts() {
        InMemoryExchange exchange = get("/comments", "text/html,application/xhtml+xml,*/*;q=0.8");

        assertEquals(200, exchange.status(), exchange::responseText);
        assertTrue(exchange.responseHeader("Content-Type").startsWith("text/plain"), exchange.responseHeader("Content-Type"));
        assertEquals("nosniff", exchange.responseHeader("X-Content-Type-Options"));
    }

    @Test
    void theToStringOfAnEntityIsPlainTextForAWildcardToo() {
        InMemoryExchange exchange = get("/comments", "*/*");

        assertTrue(exchange.responseHeader("Content-Type").startsWith("text/plain"), exchange.responseHeader("Content-Type"));
    }

    /** §4.2.3 writes a String as it is: what the method returns is the application's own text. */
    @Test
    void aStringKeepsTheMediaTypeTheMethodNegotiated() {
        InMemoryExchange exchange = get("/comments/text", "text/html");

        assertTrue(exchange.responseHeader("Content-Type").startsWith("text/html"), exchange.responseHeader("Content-Type"));
    }
}
