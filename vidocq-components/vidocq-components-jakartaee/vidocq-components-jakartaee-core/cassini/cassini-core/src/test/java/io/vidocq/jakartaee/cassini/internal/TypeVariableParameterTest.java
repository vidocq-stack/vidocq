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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A resource method inherited from a generic class, whose parameter is typed by a type variable the resource class
 * binds ({@code GenBase<T>}, {@code StringResource extends GenBase<String>}), is served with the type the resource
 * class gives it (Jakarta REST 4.0 §3.3.2, §3.6). Cassini answered 404 on every such route (vidocq-security-scans#181).
 */
class TypeVariableParameterTest {

    private static final String TEXT = MediaType.TEXT_PLAIN;

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    public abstract static class GenBase<T> {
        @GET
        @Path("id/{id}")
        @Produces(TEXT)
        public String byId(@PathParam("id") T id) {
            return id.getClass().getSimpleName() + " " + id;
        }

        @GET
        @Path("query")
        @Produces(TEXT)
        public String byQuery(@QueryParam("v") T value) {
            return value.getClass().getSimpleName() + " " + value;
        }

        @POST
        @Consumes(TEXT)
        @Produces(TEXT)
        public String post(T body) {
            return body.getClass().getSimpleName() + " " + body;
        }

        @GET
        @Path("list")
        @Produces(TEXT)
        public String list(@QueryParam("v") List<T> values) {
            return values.stream().map(v -> v.getClass().getSimpleName() + " " + v).collect(Collectors.joining(","));
        }

        @GET
        @Path("echo/{v}")
        @Produces(TEXT)
        public T echo(@PathParam("v") T value) {
            return value;
        }
    }

    /** Binds the type variable of {@link GenBase} to one of its own, which its subclass binds. */
    public abstract static class Middle<U> extends GenBase<U> {
    }

    @Path("chained")
    public static class ChainedResource extends Middle<Integer> {
    }

    /** A {@code List<Integer>} as the JDK gives it, to compare a resolved type with. */
    public List<Integer> integers;

    @Path("strings")
    public static class StringResource extends GenBase<String> {
    }

    @Path("numbers")
    public static class NumberResource extends GenBase<Integer> {
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(StringResource.class, NumberResource.class, ChainedResource.class);
        }
    }).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"/strings/id/abc | String abc", "/numbers/id/42 | Integer 42",
            "/strings/query?v=abc | String abc", "/numbers/query?v=42 | Integer 42",
            "/chained/id/42 | Integer 42", "/numbers/list?v=1&v=2 | Integer 1,Integer 2", "/strings/echo/abc | abc"})
    void aParameterTypedByATypeVariableTakesTheTypeOfTheResourceClass(String path, String expected) {
        InMemoryExchange exchange = send(InMemoryExchange.get(path));
        assertEquals(200, exchange.status(), exchange::responseText);
        assertEquals(expected, exchange.responseText());
    }

    /** A parameterized type the resource class bound is the JDK's for the same type: equal, same hash, same name. */
    @Test
    void aResolvedParameterizedTypeIsTheOneTheJdkGives() throws NoSuchFieldException, NoSuchMethodException {
        Type jdk = TypeVariableParameterTest.class.getField("integers").getGenericType();
        Type resolved = MethodParameters.of(GenBase.class.getMethod("list", List.class), NumberResource.class).get(0)
                .genericType();
        assertEquals(jdk, resolved);
        assertEquals(resolved, jdk);
        assertEquals(jdk.hashCode(), resolved.hashCode());
        assertEquals("java.util.List<java.lang.Integer>", resolved.getTypeName());
        assertNotEquals(resolved, String.class);
        assertSame(GenBase.class.getMethod("post", Object.class).getGenericParameterTypes()[0],
                MethodParameters.of(GenBase.class.getMethod("post", Object.class), GenBase.class).get(0).genericType(),
                "the declaring class binds nothing");
    }

    @ParameterizedTest
    @CsvSource({"/strings, abc, String abc", "/numbers, 42, Integer 42"})
    void anEntityTypedByATypeVariableTakesTheTypeOfTheResourceClass(String path, String body, String expected) {
        InMemoryExchange exchange = send(InMemoryExchange.request("POST", path, TEXT, body));
        assertEquals(200, exchange.status(), exchange::responseText);
        assertEquals(expected, exchange.responseText());
    }
}
