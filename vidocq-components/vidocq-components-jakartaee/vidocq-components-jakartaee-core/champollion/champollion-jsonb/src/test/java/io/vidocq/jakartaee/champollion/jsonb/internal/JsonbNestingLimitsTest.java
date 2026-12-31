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

import jakarta.json.JsonValue;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeInfo;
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
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261206-109: the JSON-B readers and writers recurse once per level. The parser under them bounds the nesting of
 * a document, so a deep body ends in a {@code JsonParsingException}; a document at the limit is read and written back
 * on a stack of one megabyte, the default of a Linux x86_64 JVM, in every shape that costs more stack per level; and
 * what still overflows, a graph built in memory or a limit raised too far, ends in a {@code JsonbException}.
 */
class JsonbNestingLimitsTest {

    public record Link(int v, Link next) {}

    public record OptLink(int v, Optional<OptLink> next) {}

    public static class Tree {
        public String name;
        public List<Tree> children;
    }

    @JsonbTypeInfo(key = "@t", value = @JsonbSubtype(alias = "c", type = Cage.class))
    public interface Animal {}

    public static class Cage implements Animal {
        public Optional<Animal> inner = Optional.empty();
    }

    static final String DEPTH = "io.vidocq.champollion.jsonp.maxNestingDepth";

    /** The default nesting limit. */
    static final int LIMIT = 500;

    /** The default stack of a platform thread of a Linux x86_64 JVM. */
    static final long ONE_MEGABYTE = 1L << 20;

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

    /** {@code depth} objects, each the {@code next} of the one around it. */
    static String chain(int depth) {
        return "{\"v\":1,\"next\":".repeat(depth - 1) + "{\"v\":0}" + "}".repeat(depth - 1);
    }

    /** At most {@code depth} levels: an object, then an array, in turn, then a leaf. */
    private static String tree(int depth) {
        int nodes = (depth - 1) / 2;
        return "{\"name\":\"n\",\"children\":[".repeat(nodes) + "{\"name\":\"leaf\"}" + "]}".repeat(nodes);
    }

    /** {@code depth} polymorphic objects, each the {@code inner} of the one around it. */
    private static String cages(int depth) {
        return "{\"@t\":\"c\",\"inner\":".repeat(depth - 1) + "{\"@t\":\"c\"}" + "}".repeat(depth - 1);
    }

    /**
     * What {@code work} gives, or what it throws, run on a new platform thread of a stack of {@code stackSize} bytes:
     * the stack of a virtual thread cannot be chosen, and depends on the host.
     */
    static Object onStackOf(long stackSize, Supplier<Object> work) throws InterruptedException {
        var outcome = new AtomicReference<>();
        Thread thread = new Thread(null, () -> outcome.set(work.get()), "deep-stack", stackSize);
        thread.setUncaughtExceptionHandler((t, e) -> outcome.set(e));
        thread.start();
        thread.join();
        return outcome.get();
    }

    /** Runs {@code work} on a stack of a megabyte and fails with what it threw, a {@code StackOverflowError} included. */
    private static Object onOneMegabyte(Supplier<Object> work) throws InterruptedException {
        Object outcome = onStackOf(ONE_MEGABYTE, work);
        if (outcome instanceof Throwable thrown) throw new AssertionError("failed on a stack of 1 MB", thrown);
        return outcome;
    }

    /** Reads {@code json} as {@code type} from a String, a Reader and a stream, on a virtual thread as a request is. */
    private static void eachRead(String json, Type type, Consumer<Object> check) throws InterruptedException {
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
        rejected(chain(100_000), OptLink.class);
        rejected(tree(100_000), Tree.class);
        rejected(cages(100_000), Animal.class);
    }

    @Test
    void aBodyAtTheLimitIsRead() throws InterruptedException {
        eachRead(arrays(LIMIT), Object.class, read -> assertInstanceOf(List.class, read));
        eachRead(objects(LIMIT), Map.class, read -> assertInstanceOf(Map.class, read));
        eachRead(chain(LIMIT), Link.class, read -> assertEquals(1, ((Link) read).v()));
        eachRead(tree(LIMIT), Tree.class, read -> assertEquals("n", ((Tree) read).name));
        rejected(arrays(LIMIT + 1), Object.class);
        rejected(chain(LIMIT + 1), Link.class);
    }

    /** Each shape at the limit, read then written back, on a fresh stack of a megabyte. */
    @Test
    void everyShapeAtTheLimitFitsAStackOfOneMegabyte() throws InterruptedException {
        String links = chain(LIMIT);
        assertEquals(links, onOneMegabyte(() -> jsonb.toJson(jsonb.fromJson(links, Link.class))));
        assertEquals(links, onOneMegabyte(() -> jsonb.toJson(jsonb.fromJson(links, OptLink.class))));
        String polymorphic = cages(LIMIT);
        assertEquals(polymorphic, onOneMegabyte(() -> jsonb.toJson(jsonb.fromJson(polymorphic, Animal.class))));
        String trees = tree(LIMIT);
        assertInstanceOf(String.class, onOneMegabyte(() -> jsonb.toJson(jsonb.fromJson(trees, Tree.class))));
        String lists = arrays(LIMIT);
        assertEquals(lists, onOneMegabyte(() -> jsonb.toJson(jsonb.fromJson(lists, Object.class))));
        String maps = objects(LIMIT);
        assertEquals(maps, onOneMegabyte(() -> jsonb.toJson(jsonb.fromJson(maps, Map.class))));
    }

    /** A graph built in memory has no limit: writing it overflows, and that ends in a {@code JsonbException}. */
    @Test
    void aGraphTooDeepToWriteEndsInAJsonbException() throws InterruptedException {
        Link deep = null;
        for (int i = 0; i < 100_000; i++) deep = new Link(i, deep);
        Link graph = deep;
        Object thrown = onStackOf(ONE_MEGABYTE, () -> jsonb.toJson(graph));
        assertInstanceOf(JsonbException.class, thrown);
        assertInstanceOf(StackOverflowError.class, ((Throwable) thrown).getCause());
        // The same Jsonb writes and reads on.
        assertEquals("{\"v\":0}", jsonb.toJson(new Link(0, null)));
    }

    /** A limit raised past what the stack holds: the overflow of the readers ends in a {@code JsonbException}. */
    @Test
    void aLimitRaisedTooFarEndsInAJsonbException() throws InterruptedException {
        String deep = chain(100_000);
        Object thrown = withProperty(DEPTH, "1000000",
                () -> onStackOf(ONE_MEGABYTE, () -> jsonb.fromJson(deep, OptLink.class)));
        assertInstanceOf(JsonbException.class, thrown);
        assertInstanceOf(StackOverflowError.class, ((Throwable) thrown).getCause());
        assertEquals(1, jsonb.fromJson(chain(3), Link.class).v());
    }

    /** {@code Jsonb} keeps its parser between two reads: the system property is read again at each one. */
    @Test
    void theSystemPropertyAppliesToTheParserJsonbKeeps() throws InterruptedException {
        assertEquals(1, jsonb.fromJson(chain(3), Link.class).v());
        String three = chain(3);
        var reader = new StringReader(three);
        withProperty(DEPTH, "2", () -> {
            assertThrows(JsonParsingException.class, () -> jsonb.fromJson(three, Link.class));
            assertThrows(JsonParsingException.class, () -> jsonb.fromJson(reader, Link.class));
            return null;
        });
        assertEquals(1, jsonb.fromJson(chain(3), Link.class).v());
    }

    /** Runs {@code action} with the system property {@code name} set, then gives it back its earlier value. */
    private static Object withProperty(String name, String value, Callable<Object> action)
            throws InterruptedException {
        String before = System.getProperty(name);
        System.setProperty(name, value);
        try {
            return action.call();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            if (before == null) System.clearProperty(name);
            else System.setProperty(name, before);
        }
    }

    @Test
    void theMessageNamesTheProperty() {
        String beyond = chain(LIMIT + 1);
        var e = assertThrows(JsonParsingException.class, () -> jsonb.fromJson(beyond, Link.class));
        assertTrue(e.getMessage().contains(DEPTH), e::getMessage);
    }
}
