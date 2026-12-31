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
package io.vidocq.jakartaee.champollion.codegen.apt;

import jakarta.json.stream.JsonParsingException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The generated bindings, the {@code @JsonbStatic} ones and the runtime readers recurse once per level of the body
 * they read: a deep body ends in a {@code JsonParsingException} of the parser, not in a {@code StackOverflowError}
 * (BUG-20261206-109). A body at the default limit of 500 levels is read and written on a stack of one megabyte.
 */
class DeepBodyBindingsTest {

    /** The default nesting limit. */
    private static final int LIMIT = 500;

    private static final Map<String, String> SOURCES = Map.of(
            "deep.DeepResource", """
                    package deep;
                    import jakarta.ws.rs.*;
                    @Path("/deep")
                    public class DeepResource {
                        @POST public void tree(Node node) { }
                        @POST @Path("chain") public void chain(Link link) { }
                    }
                    """,
            "deep.Node", """
                    package deep;
                    public record Node(String name, java.util.List<Node> children) {}
                    """,
            "deep.Link", """
                    package deep;
                    public record Link(int v, Link next) {}
                    """,
            "deep.StaticNode", """
                    package deep;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticNode(String name, java.util.List<StaticNode> children) {}
                    """,
            "deep.StaticLink", """
                    package deep;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticLink(int v, StaticLink next) {}
                    """);

    @TempDir
    static Path tmp;

    private static GeneratedBindings bindings;

    @BeforeAll
    static void compile() throws Exception {
        bindings = GeneratedBindings.compile(tmp, SOURCES);
    }

    @AfterAll
    static void close() throws Exception {
        bindings.close();
    }

    /** At most {@code depth} levels of JSON, one less when it is even: an object, then an array, in turn, then a leaf. */
    private static String tree(int depth) {
        int nodes = (depth - 1) / 2;
        return "{\"name\":\"n\",\"children\":[".repeat(nodes) + "{\"name\":\"leaf\"}" + "]}".repeat(nodes);
    }

    /** {@code depth} objects, each the {@code next} of the one around it. */
    private static String chain(int depth) {
        return "{\"v\":1,\"next\":".repeat(depth - 1) + "{\"v\":0}" + "}".repeat(depth - 1);
    }

    private static String body(String type, int depth) {
        return type.endsWith("Node") ? tree(depth) : chain(depth);
    }

    /** Runs {@code read} on a virtual thread, and gives back what it threw, or its result. */
    private static Object onVirtualThread(Callable<Object> read) throws InterruptedException {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            return executor.submit(read).get();
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"deep.Node", "deep.Link", "deep.StaticNode", "deep.StaticLink"})
    void aDeepBodyEndsInAParsingExceptionThroughTheGeneratedBinding(String type) throws Exception {
        assertTrue(bindings.hasBinding(type), type + " must have a generated binding");
        String json = body(type, 40_000);
        Object thrown = onVirtualThread(() -> bindings.readStatic(type, json));
        assertInstanceOf(JsonParsingException.class, thrown);
        assertTrue(((Throwable) thrown).getMessage().contains("io.vidocq.champollion.jsonp.maxNestingDepth"),
                ((Throwable) thrown)::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"deep.Node", "deep.Link"})
    void aDeepBodyEndsInAParsingExceptionThroughTheRuntimeReaders(String type) throws Exception {
        String json = body(type, 40_000);
        assertInstanceOf(JsonParsingException.class, onVirtualThread(() -> bindings.readRuntime(type, json)));
    }

    /**
     * Runs {@code work} on a new platform thread of a stack of a megabyte, the default of a Linux x86_64 JVM (that of a
     * virtual thread cannot be chosen), and gives back what it threw, or its result.
     */
    private static Object onOneMegabyte(Callable<Object> work) throws InterruptedException {
        var outcome = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                outcome.set(work.call());
            } catch (Exception e) {
                outcome.set(e);
            }
        }, "deep-stack", 1L << 20);
        thread.setUncaughtExceptionHandler((t, e) -> outcome.set(e));
        thread.start();
        thread.join();
        return outcome.get();
    }

    @ParameterizedTest
    @ValueSource(strings = {"deep.Node", "deep.Link", "deep.StaticNode", "deep.StaticLink"})
    void aBodyAtTheLimitIsReadAndWrittenThroughEveryBindingOnAStackOfOneMegabyte(String type) throws Exception {
        String json = body(type, LIMIT);
        Object generated = onOneMegabyte(() -> bindings.readStatic(type, json));
        assertInstanceOf(bindings.type(type), generated, () -> String.valueOf(generated));
        Object written = onOneMegabyte(() -> bindings.writeStatic(type, generated));
        assertInstanceOf(String.class, written, () -> String.valueOf(written));
        Object runtime = onOneMegabyte(() -> bindings.readRuntime(type, json));
        assertInstanceOf(bindings.type(type), runtime, () -> String.valueOf(runtime));
        String beyond = body(type, LIMIT + 2);
        assertThrows(JsonParsingException.class, () -> bindings.readStatic(type, beyond));
    }
}
