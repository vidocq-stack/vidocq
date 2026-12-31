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

import jakarta.json.Json;
import jakarta.json.stream.JsonParser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Reader;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A generated binding reads a nested object through a parser that gives back its first event: it must not wrap the
 * parser once more per level, or each token of a deeply nested body goes through as many wrappers as there are
 * levels above it (BUG-20261204-09). The test counts those wrappers at each read of the source instead of timing.
 */
class NestedBindingsCostTest {

    /** Two levels each, an object and its array, below the parser's nesting limit of 500 (BUG-20261206-109). */
    private static final int DEEP = 240;

    private static final Map<String, String> SOURCES = Map.of(
            "tree.TreeResource", """
                    package tree;
                    import jakarta.ws.rs.*;
                    @Path("/trees")
                    public class TreeResource {
                        @POST public void add(Node node) { }
                    }
                    """,
            "tree.Node", """
                    package tree;
                    public record Node(String name, java.util.List<Node> children) {}
                    """,
            "tree.StaticNode", """
                    package tree;
                    @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                    public record StaticNode(String name, java.util.List<StaticNode> children) {}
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

    private static String tree(int depth) {
        return "{\"name\":\"n\",\"children\":[".repeat(depth) + "{\"name\":\"leaf\",\"children\":[]}"
                + "]}".repeat(depth);
    }

    private static int wrappersReading(String type, String json) throws Exception {
        var source = new Source(json);
        try (JsonParser p = Json.createParser(source)) {
            bindings.binding(type).read(p);
        }
        return source.most;
    }

    private static void assertDepthCostsNothing(String type) throws Exception {
        assertTrue(bindings.hasBinding(type), type + " must have a generated binding");
        int flat = wrappersReading(type, tree(1));
        int deep = wrappersReading(type, tree(DEEP));
        assertEquals(flat, deep, () -> "a read " + DEEP + " levels down goes through more wrappers than a flat one");
    }

    @Test
    void theBindingOfAResourceType() throws Exception {
        assertDepthCostsNothing("tree.Node");
    }

    @Test
    void theBindingOfAJsonbStaticRecord() throws Exception {
        assertDepthCostsNothing("tree.StaticNode");
    }

    /** Gives one character per read, and keeps the most parser wrappers (parsers outside JSON-P) seen on a read. */
    private static final class Source extends Reader {

        private static final StackWalker STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

        private final String text;
        private int next;
        private int most;

        Source(String text) {
            this.text = text;
        }

        @Override
        public int read(char[] into, int at, int room) {
            most = Math.max(most, STACK.walk(s -> (int) s.map(StackWalker.StackFrame::getDeclaringClass)
                    .filter(c -> JsonParser.class.isAssignableFrom(c)
                            && !c.getPackageName().startsWith("io.vidocq.jakartaee.champollion.jsonp"))
                    .count()));
            if (next >= text.length()) return -1;
            if (room <= 0) return 0;
            into[at] = text.charAt(next++);
            return 1;
        }

        @Override
        public void close() {
            // nothing held
        }
    }
}
