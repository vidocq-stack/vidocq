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
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.stream.JsonParser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * BUG-20261210-102: a deserializer of a member that hands the value back to its context, for a type that holds the
 * member again, must not add a parser wrapper per level: each one forwards every call of the levels below it, and a
 * body nested a few hundred levels then cost depth x tokens. The test counts the wrappers each read goes through, the
 * same for a deep body as for a flat one, instead of timing them.
 */
@DisplayName("JSON-B — a member deserializer that recurses through its context costs what a flat read does (BUG-20261210-102)")
class RecursiveDeserializerCostTest {

    /** Below the parser's nesting limit of 500 levels, with the levels the body adds. */
    private static final int DEEP = 450;
    /** Two levels each, an object and its array. */
    private static final int DEEP_LISTS = 220;

    public static class Node {
        public String name;
        @JsonbTypeDeserializer(ThroughContext.class)
        public Node child;
    }

    /** Hands the value back to the context, as most deserializers of a member do. */
    public static final class ThroughContext implements JsonbDeserializer<Node> {
        @Override
        public Node deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            return ctx.deserialize(Node.class, parser);
        }
    }

    public static class Tree {
        public String name;
        @JsonbTypeDeserializer(EachThroughContext.class)
        public List<Tree> children;
    }

    /** Walks the array and hands each element to the context: the loop of the {@code JsonbDeserializer} Javadoc. */
    public static final class EachThroughContext implements JsonbDeserializer<List<Tree>> {
        @Override
        public List<Tree> deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            List<Tree> trees = new ArrayList<>();
            while (parser.hasNext()) {
                if (parser.next() == JsonParser.Event.START_OBJECT) trees.add(ctx.deserialize(Tree.class, parser));
            }
            return trees;
        }
    }

    public static final class Pair {
        final String name;
        final Pair next;

        @JsonbCreator
        public Pair(@JsonbProperty("name") String name,
                    @JsonbProperty("next") @JsonbTypeDeserializer(CreatorThroughContext.class) Pair next) {
            this.name = name;
            this.next = next;
        }
    }

    /** A creator parameter's deserializer is given the parser before the value and reads it itself. */
    public static final class CreatorThroughContext implements JsonbDeserializer<Pair> {
        @Override
        public Pair deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            parser.next();
            return ctx.deserialize(Pair.class, parser);
        }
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
        assertNotNull(jsonb.fromJson(source, type));
        return source.mostWrappers();
    }

    private static void assertSameCost(Type type, IntFunction<String> body, int deep) {
        int flat = mostWrappers(body.apply(1), type);
        assertEquals(flat, mostWrappers(body.apply(deep), type),
                () -> "a read under " + deep + " levels goes through more parser wrappers than a flat one");
    }

    @Test
    void aFieldDeserializer() {
        assertSameCost(Node.class, depth -> "{\"name\":\"n\",\"child\":".repeat(depth) + "{\"name\":\"leaf\"}"
                + ",\"after\":[1,2,3]}".repeat(depth), DEEP);
    }

    @Test
    void aFieldDeserializerReadsTheValues() {
        Node root = jsonb.fromJson("{\"name\":\"a\",\"child\":{\"name\":\"b\",\"child\":{\"name\":\"c\"}}}", Node.class);
        assertEquals("c", root.child.child.name);
    }

    @Test
    void aListDeserializer() {
        assertSameCost(Tree.class, depth -> "{\"name\":\"n\",\"children\":[".repeat(depth)
                + "{\"name\":\"leaf\",\"children\":[]}" + ",{\"name\":\"x\"}]}".repeat(depth), DEEP_LISTS);
    }

    @Test
    void aCreatorParameterDeserializer() {
        assertSameCost(Pair.class, depth -> "{\"name\":\"n\",\"next\":".repeat(depth) + "{\"name\":\"leaf\"}"
                + "}".repeat(depth), DEEP);
        assertEquals("b", jsonb.fromJson("{\"name\":\"a\",\"next\":{\"name\":\"b\"}}", Pair.class).next.name);
    }
}
