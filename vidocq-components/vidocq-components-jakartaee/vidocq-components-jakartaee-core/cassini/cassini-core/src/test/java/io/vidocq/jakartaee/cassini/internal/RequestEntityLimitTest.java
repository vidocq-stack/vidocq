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
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request body is read with a bound when the transport sets none: {@code io.vidocq.cassini.maxEntitySize} bytes,
 * one more is a {@code 413}, whatever reads it (an entity, an {@code InputStream} parameter, form parameters). The JDK
 * and servlet transports hand the raw stream over, and Cassini read it whole with no bound
 * (vidocq-security-scans#131, scan finding {@code 20261203-F7}). A transport that bounds the body itself, as Chappe,
 * is trusted, unless a filter replaced the stream.
 */
class RequestEntityLimitTest {

    private static final String PROPERTY = "io.vidocq.cassini.maxEntitySize";
    private static final String SIXTEEN = "0123456789abcdef";
    private static final String SEVENTEEN = SIXTEEN + "!";

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @BeforeEach
    void bound() {
        System.setProperty(PROPERTY, "16");
    }

    @AfterEach
    void clear() {
        System.clearProperty(PROPERTY);
    }

    @Path("/in")
    public static class Inbox {
        @POST @Consumes(MediaType.TEXT_PLAIN)
        public String text(String body) { return body; }

        @POST @Path("/stream") @Consumes(MediaType.APPLICATION_OCTET_STREAM)
        public String stream(InputStream body) throws IOException { return new String(body.readAllBytes(), StandardCharsets.UTF_8); }

        @POST @Path("/form") @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        public String form(@FormParam("a") String a) { return a; }
    }

    /** Replaces the entity stream with a larger one, as a decompressing filter does. */
    public static class Inflating implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.setEntityStream(new ByteArrayInputStream((SEVENTEEN + SEVENTEEN).getBytes(StandardCharsets.UTF_8)));
        }
    }

    /** Replaces the stream the reader gets with a larger one, as a decompressing reader interceptor does. */
    public static class InflatingReader implements jakarta.ws.rs.ext.ReaderInterceptor {
        @Override
        public Object aroundReadFrom(jakarta.ws.rs.ext.ReaderInterceptorContext context) throws IOException {
            context.setInputStream(new ByteArrayInputStream((SEVENTEEN + SEVENTEEN).getBytes(StandardCharsets.UTF_8)));
            return context.proceed();
        }
    }

    /** Passes the stream on, wrapped as a buffering or a logging interceptor does. */
    public static class PassingReader implements jakarta.ws.rs.ext.ReaderInterceptor {
        @Override
        public Object aroundReadFrom(jakarta.ws.rs.ext.ReaderInterceptorContext context) throws IOException {
            context.setInputStream(new java.io.BufferedInputStream(context.getInputStream()));
            return context.proceed();
        }
    }

    @Test
    void aBodyAtTheBoundIsRead() {
        InMemoryExchange exchange = dispatch(InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, SIXTEEN));

        assertEquals(200, exchange.status());
        assertEquals(SIXTEEN, exchange.responseText());
    }

    @Test
    void aBodyPastTheBoundIsTooLarge() {
        assertEquals(413, dispatch(InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, SEVENTEEN)).status());
    }

    @Test
    void aBodyWithNoContentLengthPastTheBoundIsTooLarge() {
        InMemoryExchange chunked = InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, SEVENTEEN)
                .replaceHeader("Content-Length", null);

        assertEquals(413, dispatch(chunked).status());
    }

    @Test
    void aContentLengthPastTheBoundIsTooLargeBeforeAnythingIsRead() {
        InMemoryExchange announced = InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, "small")
                .replaceHeader("Content-Length", "1000000000");

        assertEquals(413, dispatch(announced).status());
    }

    @Test
    void anInputStreamParameterIsBounded() {
        assertEquals(413, dispatch(InMemoryExchange.post("/in/stream", MediaType.APPLICATION_OCTET_STREAM, SEVENTEEN))
                .status());
    }

    @Test
    void formParametersAreBounded() {
        assertEquals(413, dispatch(InMemoryExchange.post("/in/form", MediaType.APPLICATION_FORM_URLENCODED,
                "a=" + SEVENTEEN)).status());
    }

    @Test
    void aTransportThatBoundsTheBodyIsTrusted() {
        InMemoryExchange exchange = dispatch(InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, SEVENTEEN)
                .transportBoundsBody());

        assertEquals(200, exchange.status());
        assertEquals(SEVENTEEN, exchange.responseText());
    }

    @Test
    void aStreamAFilterSetIsBoundedWhateverTheTransport() {
        InMemoryExchange exchange = InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, "small").transportBoundsBody();

        assertEquals(413, dispatch(exchange, new Inflating()).status());
    }

    @Test
    void aStreamAReaderInterceptorSetIsBoundedWhateverTheTransport() {
        InMemoryExchange exchange = InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, "small").transportBoundsBody();

        assertEquals(413, dispatch(exchange, new InflatingReader()).status());
    }

    @Test
    void aStreamAReaderInterceptorWrappedStaysReadUpToTheBound() {
        InMemoryExchange exchange = InMemoryExchange.post("/in", MediaType.TEXT_PLAIN, SIXTEEN);

        InMemoryExchange done = dispatch(exchange, new PassingReader());

        assertEquals(200, done.status());
        assertEquals(SIXTEEN, done.responseText());
    }

    private static InMemoryExchange dispatch(InMemoryExchange exchange, Object... providers) {
        var builder = new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(Inbox.class);
            }
        });
        for (Object p : providers) builder.provider(p);
        builder.build().adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }
}
