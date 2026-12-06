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
package io.vidocq.champollion.jsonb.internal;

import jakarta.json.JsonValue;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonParsingException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * BUG-20261206-109: the JSON-B readers recurse once per level of the body; the parser under them bounds its nesting,
 * so a deep body ends in a {@code JsonParsingException}, not in a {@code StackOverflowError}.
 */
class JsonbNestingLimitsTest {

    public record Link(int v, Link next) {}

    public static class Tree {
        public String name;
        public List<Tree> children;
    }

    private static final String DEPTH = "io.vidocq.champollion.jsonp.maxNestingDepth";

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    private static String arrays(int depth) {
        return "[".repeat(depth) + "]".repeat(depth);
    }

    private static String objects(int depth) {
        return "{\"a\":".repeat(depth - 1) + "{}" + "}".repeat(depth - 1);
    }

    private static String chain(int depth) {
        return "{\"v\":1,\"next\":".repeat(depth - 1) + "{\"v\":0}" + "}".repeat(depth - 1);
    }

    /** At most {@code depth} levels: an object, then an array, in turn, then a leaf. */
    private static String tree(int depth) {
        int nodes = (depth - 1) / 2;
        return "{\"name\":\"n\",\"children\":[".repeat(nodes) + "{\"name\":\"leaf\"}" + "]}".repeat(nodes);
    }

    /** Reads {@code json} as {@code type} from a String, a Reader and a stream, on a virtual thread as a request is. */
    private static void eachRead(String json, Type type, java.util.function.Consumer<Object> check)
            throws InterruptedException {
        List<Callable<Object>> reads = List.of(
                () -> jsonb.fromJson(json, type),
                () -> jsonb.fromJson(new StringReader(json), type),
                () -> jsonb.fromJson(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), type));
        for (Callable<Object> read : reads) {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                check.accept(executor.submit(read).get());
            } catch (ExecutionException e) {
                check.accept(e.getCause());
            }
        }
    }

    /**
     * The read fails with the parser's exception, given as is or as the cause of a {@code JsonbException} where the
     * reader of a property wraps what it catches.
     */
    private static void rejected(String json, Type type) throws InterruptedException {
        eachRead(json, type, thrown -> {
            Object cause = thrown instanceof JsonbException wrapped ? wrapped.getCause() : thrown;
            assertInstanceOf(JsonParsingException.class, cause, () -> String.valueOf(thrown));
        });
    }

    @Test
    void aDeepBodyEndsInAParsingException() throws InterruptedException {
        rejected(arrays(100_000), Object.class);
        rejected(arrays(100_000), List.class);
        rejected(arrays(100_000), Object[].class);
        rejected(objects(100_000), Map.class);
        rejected(objects(100_000), JsonValue.class);
        rejected(chain(100_000), Link.class);
        rejected(tree(100_000), Tree.class);
    }

    @Test
    void aBodyAtTheLimitIsRead() throws InterruptedException {
        eachRead(arrays(1000), Object.class, read -> assertInstanceOf(List.class, read));
        eachRead(objects(1000), Map.class, read -> assertInstanceOf(Map.class, read));
        eachRead(chain(1000), Link.class, read -> assertEquals(1, ((Link) read).v()));
        eachRead(tree(1000), Tree.class, read -> assertEquals("n", ((Tree) read).name));
        rejected(arrays(1001), Object.class);
        rejected(chain(1001), Link.class);
    }

    /** {@code Jsonb} keeps its parser between two reads: the system property is read again at each one. */
    @Test
    void theSystemPropertyAppliesToTheParserJsonbKeeps() {
        assertEquals(1, ((Link) jsonb.fromJson(chain(3), Link.class)).v());
        System.setProperty(DEPTH, "2");
        try {
            assertThrows(JsonParsingException.class, () -> jsonb.fromJson(chain(3), Link.class));
            assertThrows(JsonParsingException.class, () -> jsonb.fromJson(new StringReader(chain(3)), Link.class));
        } finally {
            System.clearProperty(DEPTH);
        }
        assertEquals(1, ((Link) jsonb.fromJson(chain(3), Link.class)).v());
    }
}
