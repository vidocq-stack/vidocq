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

import io.vidocq.jakartaee.cassini.internal.gen.InjectionSupportImpl;
import io.vidocq.jakartaee.cassini.internal.gen.RuntimeAdapterGenerator;
import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.gen.ResourceAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261204-01: {@code new BigDecimal(text)} and {@code new BigInteger(text)} grow faster than the length of the
 * text, so the request text they read is bounded, wherever it comes from; and the message of a refused value no longer
 * repeats the whole of it.
 */
class RequestNumberBoundTest {

    private static final String PROPERTY = "io.vidocq.cassini.maxNumberLength";
    private static final String FORM = "application/x-www-form-urlencoded";

    private static final String LONGEST = "7".repeat(1_000);
    private static final String TOO_LONG = "7".repeat(1_001);

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    public static class Bean {
        @QueryParam("n") BigDecimal n;
    }

    @Path("/num")
    public static class Numbers {
        @GET
        @Path("/query")
        public String query(@QueryParam("n") BigDecimal n) {
            return String.valueOf(n);
        }

        @GET
        @Path("/list")
        public String list(@QueryParam("n") List<BigInteger> n) {
            return String.valueOf(n);
        }

        @GET
        @Path("/path/{n}")
        public String path(@PathParam("n") BigInteger n) {
            return String.valueOf(n);
        }

        @GET
        @Path("/matrix")
        public String matrix(@MatrixParam("n") BigDecimal n) {
            return String.valueOf(n);
        }

        @GET
        @Path("/header")
        public String header(@HeaderParam("X-N") BigDecimal n) {
            return String.valueOf(n);
        }

        @GET
        @Path("/cookie")
        public String cookie(@CookieParam("n") BigInteger n) {
            return String.valueOf(n);
        }

        @POST
        @Path("/form")
        @Consumes(FORM)
        public String form(@FormParam("n") BigDecimal n) {
            return String.valueOf(n);
        }

        @GET
        @Path("/bean")
        public String bean(@BeanParam Bean bean) {
            return String.valueOf(bean.n);
        }

        @POST
        @Path("/decimal")
        @Consumes("text/plain")
        public String decimal(BigDecimal n) {
            return String.valueOf(n);
        }

        @POST
        @Path("/integer")
        @Consumes("text/plain")
        public String integer(BigInteger n) {
            return String.valueOf(n);
        }

        @POST
        @Path("/number")
        @Consumes("text/plain")
        public String number(Number n) {
            return String.valueOf(n);
        }

        @POST
        @Path("/int")
        @Consumes("text/plain")
        public String primitive(int n) {
            return String.valueOf(n);
        }

        @POST
        @Path("/boolean")
        @Consumes("text/plain")
        public String bool(boolean b) {
            return String.valueOf(b);
        }

        @GET
        @Path("/int")
        public String intQuery(@QueryParam("n") int n) {
            return String.valueOf(n);
        }

        @GET
        @Path("/uri")
        public String uri(@QueryParam("u") URI u) {
            return String.valueOf(u);
        }
    }

    @Path("/num-fields")
    public static class Fields {
        @QueryParam("n") BigInteger n;

        @GET
        public String get() {
            return String.valueOf(n);
        }
    }

    /** The common mapper that puts the message of the exception in the answer. */
    @Provider
    public static class Echo implements ExceptionMapper<WebApplicationException> {
        @Override
        public Response toResponse(WebApplicationException e) {
            return Response.status(e.getResponse().getStatus()).type("text/plain")
                    .entity(String.valueOf(e.getMessage())).build();
        }
    }

    private static final CassiniStack STACK = stack(Set.of(Numbers.class, Fields.class));
    private static final CassiniStack ECHOING = stack(Set.of(Numbers.class, Fields.class, Echo.class));

    private static CassiniStack stack(Set<Class<?>> classes) {
        return new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return classes;
            }
        }).build();
    }

    private static InMemoryExchange send(CassiniStack stack, InMemoryExchange exchange) {
        stack.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    private static InMemoryExchange get(String path) {
        return InMemoryExchange.request("GET", path, null, null);
    }

    private static InMemoryExchange post(String path, String contentType, String body) {
        return InMemoryExchange.request("POST", path, contentType, body);
    }

    private static List<InMemoryExchange> everySource(String number) {
        return List.of(
                get("/num/query?n=" + number),
                get("/num/list?n=1&n=" + number),
                get("/num/path/" + number),
                get("/num/matrix;n=" + number),
                get("/num/header").header("X-N", number),
                get("/num/cookie").header("Cookie", "n=" + number),
                post("/num/form", FORM, "n=" + number),
                get("/num/bean?n=" + number),
                get("/num-fields?n=" + number),
                post("/num/decimal", "text/plain", number),
                post("/num/integer", "text/plain", number),
                post("/num/number", "text/plain", number));
    }

    @Test
    void aNumberAtTheLimitIsReadFromEverySource() {
        for (InMemoryExchange exchange : everySource(LONGEST)) {
            send(STACK, exchange);
            assertEquals(200, exchange.status(), exchange.routingPath());
            assertTrue(exchange.responseText().contains(LONGEST), exchange.routingPath());
        }
    }

    @Test
    void aNumberBeyondTheLimitIsRefusedFromEverySourceAsAValueThatDoesNotConvert() {
        // §3.2: 404 for a query, path or matrix parameter, 400 for a header, cookie or form one; 400 for an entity.
        List<Integer> expected = List.of(404, 404, 404, 404, 400, 400, 400, 404, 404, 400, 400, 400);
        List<InMemoryExchange> exchanges = everySource(TOO_LONG);
        for (int i = 0; i < exchanges.size(); i++) {
            InMemoryExchange exchange = send(STACK, exchanges.get(i));
            assertEquals(expected.get(i), exchange.status(), exchange.routingPath());
        }
    }

    @Test
    void theRefusalNamesTheSystemPropertyThatSetsTheLimit() {
        for (InMemoryExchange exchange : everySource(TOO_LONG)) {
            send(ECHOING, exchange);
            assertTrue(exchange.responseText().contains(PROPERTY),
                    exchange.routingPath() + ": " + exchange.responseText());
        }
    }

    @Test
    void theMessageOfARefusedValueDoesNotRepeatTheWholeOfIt() {
        String huge = "x".repeat(20_000);
        String digits = "9".repeat(20_000);
        for (InMemoryExchange exchange : List.of(
                post("/num/int", "text/plain", digits),
                post("/num/boolean", "text/plain", huge),
                post("/num/decimal", "text/plain", digits),
                post("/num/integer", "text/plain", huge),
                get("/num/int?n=" + digits),
                // The checked URISyntaxException of the String constructor quotes its whole input.
                get("/num/uri?u=%20" + huge))) {
            send(ECHOING, exchange);
            String answer = exchange.responseText();
            assertTrue(answer.length() < 600, exchange.routingPath() + " answered " + answer.length() + " characters");
        }
    }

    @Test
    void theMessageOfARefusedValueStillStartsWithIt() {
        var exchange = send(ECHOING, post("/num/int", "text/plain", "nine"));
        assertEquals(400, exchange.status());
        assertTrue(exchange.responseText().startsWith("Invalid body for int: 'nine'"), exchange.responseText());
    }

    @Test
    void theSystemPropertyMovesTheLimit() {
        String previous = System.setProperty(PROPERTY, "2000");
        try {
            assertEquals(200, send(STACK, get("/num/query?n=" + "7".repeat(2_000))).status());
            assertEquals(404, send(STACK, get("/num/query?n=" + "7".repeat(2_001))).status());
            assertEquals(400, send(STACK, post("/num/integer", "text/plain", "7".repeat(2_001))).status());
        } finally {
            restore(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "many"})
    void aSystemPropertyThatIsNoPositiveIntegerIsIgnored(String value) {
        String previous = System.setProperty(PROPERTY, value);
        try {
            assertEquals(200, send(STACK, get("/num/query?n=" + LONGEST)).status());
            assertEquals(404, send(STACK, get("/num/query?n=" + TOO_LONG)).status());
        } finally {
            restore(previous);
        }
    }

    public static class Injected {
        @QueryParam("d") public BigDecimal d;
        @QueryParam("i") public List<BigInteger> i;
    }

    @Test
    void anAdapterGeneratedAtRunTimeBoundsTheFieldsItInjects() throws Exception {
        var adapter = (ResourceAdapter) RuntimeAdapterGenerator.generate(Injected.class)
                .getDeclaredConstructor().newInstance();
        var target = new Injected();
        adapter.injectFields(target, new InjectionSupportImpl(null, get("/x?d=" + LONGEST + "&i=3")), true);
        assertEquals(new BigDecimal(LONGEST), target.d);
        assertEquals(List.of(BigInteger.valueOf(3)), target.i);

        for (String query : List.of("d=" + TOO_LONG, "i=" + TOO_LONG)) {
            var support = new InjectionSupportImpl(null, get("/x?" + query));
            var refused = new Injected();
            var failure = assertThrows(WebApplicationException.class,
                    () -> adapter.injectFields(refused, support, true));
            assertEquals(404, failure.getResponse().getStatus());
        }
    }

    @Test
    void anExcerptNeverEndsOnHalfACharacter() {
        String head = "a".repeat(199);
        assertEquals(head + "...", RequestText.excerpt(head + "😀" + "tail"));
    }

    private static void restore(String previous) {
        if (previous == null) System.clearProperty(PROPERTY);
        else System.setProperty(PROPERTY, previous);
    }
}
