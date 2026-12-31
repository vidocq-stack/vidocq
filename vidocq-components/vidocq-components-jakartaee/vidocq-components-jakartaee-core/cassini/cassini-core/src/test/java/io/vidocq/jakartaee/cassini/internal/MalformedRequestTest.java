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
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request whose {@code Content-Type} or {@code Accept} is no media type, or whose target is no URI, is the client's
 * fault: it is answered {@code 400} through a {@link BadRequestException} an {@link ExceptionMapper} can see, and
 * logs nothing above DEBUG. Each gave a {@code 500} and an ERROR stack trace, at the will of any client
 * (vidocq-security-scans#141, scan findings {@code 20261203-F31} and {@code 20261203-F32}).
 */
class MalformedRequestTest {

    private static final String DISPATCH_LOGGER = DefaultCassiniHttpAdapter.class.getName();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Path("/notes")
    public static class Notes {
        @POST @Consumes(MediaType.TEXT_PLAIN)
        public String post(String note) { return note; }

        @GET @Produces(MediaType.TEXT_PLAIN)
        public String get() { return "notes"; }
    }

    /** Two methods for one path and verb: the route is picked on the media types (§3.7.2). */
    @Path("/both")
    public static class Both {
        @POST @Consumes(MediaType.TEXT_PLAIN)
        public String text(String body) { return "text"; }

        @POST @Consumes(MediaType.APPLICATION_JSON)
        public String json(String body) { return "json"; }
    }

    @Path("/query")
    public static class Query {
        @GET
        public String param(@QueryParam("x") String x) { return "x=" + x; }

        @GET @Path("/info")
        public String info(@Context UriInfo info) { return "x=" + info.getQueryParameters().getFirst("x"); }

        @GET @Path("/bug")
        public String bug() { return java.net.URI.create("%zz").toString(); }
    }

    /** Records the status a mapper is handed. */
    public static class BadRequestMapper implements ExceptionMapper<BadRequestException> {
        @Override
        public Response toResponse(BadRequestException e) {
            return Response.status(400).header("X-Mapped", "yes").build();
        }
    }

    @Test
    void aContentTypeThatIsNoMediaTypeIsABadRequest() {
        assertBadRequest(InMemoryExchange.post("/notes", "foo", "a note"));
    }

    @Test
    void anAcceptThatIsNoMediaTypeIsABadRequest() {
        assertBadRequest(InMemoryExchange.get("/notes").header("Accept", "foo"));
    }

    @Test
    void aContentTypeThatIsNoMediaTypeIsABadRequestWhenItPicksTheRoute() {
        assertBadRequest(InMemoryExchange.post("/both", "foo", "{}"));
    }

    @Test
    void aQueryParameterOfATargetThatIsNoUriIsABadRequest() {
        assertBadRequest(InMemoryExchange.get("/query").unparsableTarget("/query?x=%zz"));
    }

    @Test
    void theQueryOfUriInfoForATargetThatIsNoUriIsABadRequest() {
        assertBadRequest(InMemoryExchange.get("/query/info").unparsableTarget("/query/info?x=%zz"));
    }

    @Test
    void aBadRequestGoesThroughTheExceptionMappers() {
        InMemoryExchange exchange = dispatch(InMemoryExchange.post("/notes", "foo", "a note"), new BadRequestMapper());

        assertEquals(400, exchange.status());
        assertEquals("yes", exchange.responseHeader("X-Mapped"));
    }

    @Test
    void anUnparsableUriOfTheApplicationItselfIsStillAServerError() {
        try (LogCapture logs = LogCapture.of(DISPATCH_LOGGER)) {
            assertEquals(500, dispatch(InMemoryExchange.get("/query/bug")).status());
            assertEquals(1, logs.atOrAbove(Level.SEVERE).size(), "the application's own failure is logged");
        }
    }

    private static void assertBadRequest(InMemoryExchange request) {
        try (LogCapture logs = LogCapture.of(DISPATCH_LOGGER)) {
            assertEquals(400, dispatch(request).status());
            assertEquals(List.of(), logs.atOrAbove(Level.INFO), "a client's fault logs nothing above DEBUG");
        }
    }

    private static InMemoryExchange dispatch(InMemoryExchange exchange, Object... providers) {
        var builder = new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(Notes.class, Both.class, Query.class);
            }
        });
        for (Object p : providers) builder.provider(p);
        builder.build().adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }
}
