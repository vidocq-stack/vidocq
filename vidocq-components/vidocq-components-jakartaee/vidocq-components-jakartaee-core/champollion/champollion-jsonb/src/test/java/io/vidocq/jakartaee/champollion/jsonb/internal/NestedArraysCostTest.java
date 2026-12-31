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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Reading an array element must not wrap the parser once more per level of nesting: each wrapper forwards every call
 * of the elements below it, and a body nesting a few thousand arrays then cost depth x tokens of CPU
 * (BUG-20261204-09). The test counts the wrappers each read goes through, the same for a deep body as for a shallow
 * one, instead of timing them.
 */
@DisplayName("JSON-B — nested arrays cost what shallow ones do (BUG-20261204-09)")
class NestedArraysCostTest {

    /** Below the parser's nesting limit of 500 levels (BUG-20261206-109), with the two the body adds. */
    private static final int DEEP = 490;
    /** Two levels each, an object and its array, below the same limit. */
    private static final int DEEP_RECORDS = 240;

    public record Node(String name, List<Node> children) {}

    public static class Person {
        public String name;
        public List<Person> friends;
    }

    private static Jsonb jsonb;

    @BeforeAll
    static void create() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    private static int mostWrappers(String json, Type type) {
        var source = new WrapperCountingReader(json);
        jsonb.fromJson(source, type);
        return source.mostWrappers();
    }

    private static String arrays(int depth) {
        return "[".repeat(depth) + "\"x\",1,true,null,{\"k\":[2]}" + "]".repeat(depth);
    }

    private static void assertSameCost(Type type, java.util.function.IntFunction<String> body, int deep) {
        int flat = mostWrappers(body.apply(1), type);
        assertEquals(flat, mostWrappers(body.apply(deep), type),
                () -> "a read under " + deep + " levels goes through more parser wrappers than a flat one");
    }

    @Test
    void untypedArrays() {
        assertSameCost(Object.class, NestedArraysCostTest::arrays, DEEP);
    }

    @Test
    void listsOfObjects() {
        assertSameCost(TypeTokens.parameterized(List.class, Object.class), NestedArraysCostTest::arrays, DEEP);
    }

    @Test
    void arraysOfObjects() {
        assertSameCost(Object[].class, NestedArraysCostTest::arrays, DEEP);
    }

    @Test
    void mapsOfObjects() {
        assertSameCost(TypeTokens.parameterized(Map.class, String.class, Object.class),
                depth -> "{\"a\":" + arrays(depth) + "}", DEEP);
    }

    @Test
    void aRecordHoldingAListOfItself() {
        assertSameCost(Node.class, depth -> "{\"name\":\"n\",\"children\":[".repeat(depth)
                + "{\"name\":\"leaf\",\"children\":[]}" + "]}".repeat(depth), DEEP_RECORDS);
    }

    @Test
    void aClassHoldingAListOfItself() {
        assertSameCost(Person.class, depth -> "{\"name\":\"n\",\"friends\":[".repeat(depth)
                + "{\"name\":\"leaf\"}" + "]}".repeat(depth), DEEP_RECORDS);
    }
}
