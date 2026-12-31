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
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An {@code application/x-www-form-urlencoded} body was split whole and kept as a map entry and a list per name: a
 * 10 MiB body of distinct names retained about 30 times its size, and any form endpoint accepted it before
 * authentication (vidocq-security-scans#133, scan finding {@code 20261203-F27}). A form body now holds at most
 * {@value FormDecoder#DEFAULT_MAX_FIELDS} fields unless the system property {@value FormDecoder#MAX_FIELDS} says
 * otherwise; one more is a 413, as for the parts of a multipart body. The parser does not count a query string: the
 * dispatch counts it when the request comes in ({@link QueryParameterLimitTest}).
 */
class FormFieldLimitTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @AfterEach
    void clearProperty() {
        System.clearProperty(FormDecoder.MAX_FIELDS);
    }

    @Path("form")
    public static class FormResource {
        @POST
        @Path("param")
        @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        public String param(@FormParam("f0") String first) {
            return String.valueOf(first);
        }

        @POST
        @Path("map")
        @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        public String map(MultivaluedMap<String, String> form) {
            return String.valueOf(form.size());
        }
    }

    @Path("field")
    public static class FieldResource {
        @FormParam("f0")
        String first;

        @POST
        @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        public String field() {
            return String.valueOf(first);
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(FormResource.class, FieldResource.class);
        }
    }).build();

    /** {@code f0=v&f1=v&...}: {@code count} distinct fields. */
    private static String fields(int count) {
        return IntStream.range(0, count).mapToObj(i -> "f" + i + "=v").collect(Collectors.joining("&"));
    }

    private static InMemoryExchange post(String path, String body) {
        InMemoryExchange exchange = InMemoryExchange.post(path, MediaType.APPLICATION_FORM_URLENCODED, body);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @ParameterizedTest
    @ValueSource(strings = {"/form/param", "/form/map", "/field"})
    void aFormWithMoreFieldsThanTheLimitIsRefused(String path) {
        InMemoryExchange exchange = post(path, fields(FormDecoder.DEFAULT_MAX_FIELDS + 1));
        assertEquals(413, exchange.status(), exchange::responseText);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/form/param", "/form/map", "/field"})
    void aFormWithAsManyFieldsAsTheLimitIsRead(String path) {
        InMemoryExchange exchange = post(path, fields(FormDecoder.DEFAULT_MAX_FIELDS));
        assertEquals(200, exchange.status(), exchange::responseText);
    }

    @Test
    void theSystemPropertyRaisesTheLimit() {
        System.setProperty(FormDecoder.MAX_FIELDS, "2000");
        assertEquals("1500", post("/form/map", fields(1500)).responseText());
    }

    @Test
    void emptyPairsAndRepeatedNamesCountAsTheyAreSent() {
        byte[] repeated = IntStream.range(0, FormDecoder.DEFAULT_MAX_FIELDS + 1).mapToObj(_ -> "a")
                .collect(Collectors.joining("&")).getBytes(StandardCharsets.UTF_8);
        assertThrows(WebApplicationException.class, () -> FormDecoder.decode(repeated));
        String withEmptyPairs = "&&" + fields(FormDecoder.DEFAULT_MAX_FIELDS) + "&&";
        assertEquals(FormDecoder.DEFAULT_MAX_FIELDS,
                FormDecoder.decode(withEmptyPairs.getBytes(StandardCharsets.UTF_8)).size());
    }

    @Test
    void aQueryStringIsNotCounted() {
        assertDoesNotThrow(() -> FormDecoder.parse(fields(5000), true));
    }
}
