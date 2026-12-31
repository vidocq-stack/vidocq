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
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A list, set or sorted set of an enum, or of a type with a String constructor, as a parameter or a field of
 * a resource, resolved end to end through the in-memory stack. The adapter of such a resource is generated at run
 * time: the conversion it emits for the collection must load and give the same values as the reflective converter.
 */
class ListParameterConversionTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    public enum Color { RED, GREEN, BLUE }

    /** Only a public String constructor: no valueOf, no fromString. */
    public static final class Tag implements Comparable<Tag> {
        private final String value;

        public Tag(String value) {
            if (value.startsWith("!")) {
                throw new IllegalArgumentException("refused: " + value);
            }
            this.value = value;
        }

        @Override
        public int compareTo(Tag other) {
            return value.compareTo(other.value);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Tag tag && tag.value.equals(value);
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }

        @Override
        public String toString() {
            return "Tag(" + value + ")";
        }
    }

    public static class ColorBean {
        @QueryParam("bc") List<Color> colors;
    }

    @Path("/enum")
    public static class Enums {
        @QueryParam("fc") List<Color> fieldColors;
        @QueryParam("fd") @DefaultValue("BLUE") List<Color> defaultedColors;
        @QueryParam("fs") Set<Color> fieldSet;
        @QueryParam("fo") SortedSet<Color> fieldSorted;
        @HeaderParam("X-C") List<Color> headerColors;
        @CookieParam("c") List<Color> cookieColors;
        @MatrixParam("m") List<Color> matrixColors;
        @FormParam("c") List<Color> formColors;
        @BeanParam ColorBean bean;

        @GET
        @Path("/list")
        public String list(@QueryParam("c") List<Color> c) {
            return String.valueOf(c);
        }

        @GET
        @Path("/default")
        public String withDefault(@QueryParam("c") @DefaultValue("BLUE") List<Color> c) {
            return String.valueOf(c);
        }

        @GET
        @Path("/set")
        public String set(@QueryParam("c") Set<Color> c) {
            return String.valueOf(c);
        }

        @GET
        @Path("/sorted")
        public String sorted(@QueryParam("c") SortedSet<Color> c) {
            return String.valueOf(c);
        }

        @GET
        @Path("/array")
        public String array(@QueryParam("c") Color[] c) {
            return c == null ? "null" : Arrays.toString(c);
        }

        @GET
        @Path("/field")
        public String field() {
            return fieldColors + "|" + defaultedColors + "|" + fieldSet + "|" + fieldSorted + "|" + bean.colors;
        }

        @GET
        @Path("/field-header")
        public String fieldHeader() {
            return headerColors + "|" + cookieColors + "|" + matrixColors;
        }

        @POST
        @Path("/field-form")
        @jakarta.ws.rs.Consumes("application/x-www-form-urlencoded")
        public String fieldForm() {
            return String.valueOf(formColors);
        }

        @GET
        @Path("/header")
        public String header(@HeaderParam("X-C") List<Color> c, @CookieParam("c") List<Color> k,
                             @MatrixParam("m") List<Color> m) {
            return c + "|" + k + "|" + m;
        }

        @POST
        @Path("/form")
        @jakarta.ws.rs.Consumes("application/x-www-form-urlencoded")
        public String form(@FormParam("c") List<Color> c) {
            return String.valueOf(c);
        }
    }

    @Path("/tag")
    public static class Tags {
        @QueryParam("ft") List<Tag> fieldTags;
        @QueryParam("fs") Set<Tag> fieldSet;
        @QueryParam("fo") SortedSet<Tag> fieldSorted;

        @GET
        @Path("/list")
        public String list(@QueryParam("t") List<Tag> t) {
            return String.valueOf(t);
        }

        @GET
        @Path("/set")
        public String set(@QueryParam("t") Set<Tag> t) {
            return String.valueOf(t);
        }

        @GET
        @Path("/sorted")
        public String sorted(@QueryParam("t") SortedSet<Tag> t) {
            return String.valueOf(t);
        }

        @GET
        @Path("/array")
        public String array(@QueryParam("t") Tag[] t) {
            return t == null ? "null" : Arrays.toString(t);
        }

        @GET
        @Path("/field")
        public String field() {
            return fieldTags + "|" + fieldSet + "|" + fieldSorted;
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Enums.class, Tags.class);
        }
    }).build();

    private static InMemoryExchange send(String path) {
        var exchange = InMemoryExchange.request("GET", path, null, null);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    private static void assertBody(String expected, String path) {
        var exchange = send(path);
        assertEquals(200, exchange.status(), path);
        assertEquals(expected, exchange.responseText(), path);
    }

    @Test
    void aListOfAnEnumIsConvertedElementByElement() {
        assertBody("[RED, GREEN, RED]", "/enum/list?c=RED&c=GREEN&c=RED");
        assertBody("[BLUE]", "/enum/list?c=BLUE");
    }

    @Test
    void anAbsentListOfAnEnumIsEmptyOrTakesItsDefault() {
        assertBody("[]", "/enum/list");
        assertBody("[BLUE]", "/enum/default");
        assertBody("[RED]", "/enum/default?c=RED");
    }

    @Test
    void anUnknownConstantInAListOfAnEnumParameterIsA404() {
        // §3.2: a conversion failure of a @QueryParam is a 404 (BUG-20261220-02)
        assertEquals(404, send("/enum/list?c=RED&c=PURPLE").status());
    }

    @Test
    void aSetAndASortedSetOfAnEnumAreConverted() {
        assertBody("[GREEN, RED]", "/enum/set?c=GREEN&c=RED&c=GREEN");
        assertBody("[RED, GREEN]", "/enum/sorted?c=GREEN&c=RED&c=GREEN");
    }

    @Test
    void aListSetAndSortedSetOfAnEnumAreInjectedInFields() {
        assertBody("[GREEN, RED, GREEN]|[BLUE]|[GREEN, RED]|[RED, GREEN]|[BLUE, RED]",
                "/enum/field?fc=GREEN&fc=RED&fc=GREEN&fs=GREEN&fs=RED&fs=GREEN&fo=GREEN&fo=RED&bc=BLUE&bc=RED");
        assertBody("[RED]|[BLUE]|null|null|null", "/enum/field?fc=RED");
        assertBody("null|[GREEN]|null|null|null", "/enum/field?fd=GREEN");
    }

    @Test
    void anUnknownConstantInACollectionOfAnEnumFieldIsA404() {
        // a List, a Set and a SortedSet alike: the SortedSet answered 500, its TreeSet refusing the null
        // element the others held (BUG-20261220-02)
        assertEquals(404, send("/enum/field?fc=RED&fc=PURPLE").status());
        assertEquals(404, send("/enum/field?fs=RED&fs=PURPLE").status());
        assertEquals(404, send("/enum/field?fo=RED&fo=PURPLE").status());
    }

    @Test
    void anUnknownConstantInAHeaderIsA400() {
        var exchange = InMemoryExchange.request("GET", "/enum/header", null, null).header("X-C", "PURPLE");
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(400, exchange.status());
    }

    @Test
    void aListOfAnEnumIsReadFromHeaderCookieAndMatrixParameters() {
        var exchange = InMemoryExchange.request("GET", "/enum/header;m=RED;m=BLUE", null, null)
                .header("X-C", "GREEN").header("X-C", "RED").header("Cookie", "c=BLUE");
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(200, exchange.status());
        assertEquals("[GREEN, RED]|[BLUE]|[RED, BLUE]", exchange.responseText());
    }

    @Test
    void aListOfAnEnumFieldIsReadFromHeaderCookieMatrixAndForm() {
        var exchange = InMemoryExchange.request("GET", "/enum/field-header;m=RED;m=BLUE", null, null)
                .header("X-C", "GREEN").header("X-C", "RED").header("Cookie", "c=BLUE");
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(200, exchange.status());
        assertEquals("[GREEN, RED]|[BLUE]|[RED, BLUE]", exchange.responseText());

        var form = InMemoryExchange.request("POST", "/enum/field-form", "application/x-www-form-urlencoded",
                "c=RED&c=GREEN");
        STACK.adapter().dispatch(form).toCompletableFuture().join();
        assertEquals(200, form.status());
        assertEquals("[RED, GREEN]", form.responseText());
    }

    @Test
    void aListOfAnEnumIsReadFromAForm() {
        var exchange = InMemoryExchange.request("POST", "/enum/form", "application/x-www-form-urlencoded",
                "c=RED&c=GREEN");
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(200, exchange.status());
        assertEquals("[RED, GREEN]", exchange.responseText());
    }

    @Test
    void aListOfATypeWithAStringConstructorIsConvertedElementByElement() {
        assertBody("[Tag(a), Tag(b), Tag(a)]", "/tag/list?t=a&t=b&t=a");
        assertBody("[]", "/tag/list");
        assertBody("null|null|null", "/tag/field");
    }

    @Test
    void aSetAndASortedSetOfATypeWithAStringConstructorAreConverted() {
        assertBody("[Tag(b)]", "/tag/set?t=b");
        assertBody("[Tag(a), Tag(b)]", "/tag/sorted?t=b&t=a");
        assertBody("[Tag(b)]|[Tag(b)]|[Tag(a), Tag(b)]", "/tag/field?ft=b&fs=b&fs=b&fo=b&fo=a");
        assertBody("[Tag(a), Tag(b), Tag(a)]|null|null", "/tag/field?ft=a&ft=b&ft=a");
    }

    @Test
    void anElementTheStringConstructorRefusesIsA404() {
        assertEquals(404, send("/tag/list?t=a&t=!x").status());
        assertEquals(404, send("/tag/field?ft=!x").status());
        assertEquals(404, send("/tag/field?fs=a&fs=!x").status());
        assertEquals(404, send("/tag/field?fo=!x").status());
    }
}
