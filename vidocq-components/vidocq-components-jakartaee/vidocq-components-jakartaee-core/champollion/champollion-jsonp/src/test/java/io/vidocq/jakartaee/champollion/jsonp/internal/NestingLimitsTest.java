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
package io.vidocq.jakartaee.champollion.jsonp.internal;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.stream.JsonParser;
import jakarta.json.stream.JsonParsingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-20261206-109: a bound on the nesting depth of a parsed document, so that a deep body ends in an exception. */
class NestingLimitsTest {

    private static final String DEPTH = "io.vidocq.champollion.jsonp.maxNestingDepth";

    /** The default limit. */
    private static final int LIMIT = 500;

    /** {@code depth} arrays, one in the other. */
    private static String arrays(int depth) {
        return "[".repeat(depth) + "]".repeat(depth);
    }

    /** {@code depth} objects, one in the other, the innermost empty. */
    private static String objects(int depth) {
        return "{\"a\":".repeat(depth - 1) + "{}" + "}".repeat(depth - 1);
    }

    /** Objects and arrays in turn: {@code {"a":[{"a":[...]}]}}. */
    private static String mixed(int depth) {
        var open = new StringBuilder();
        var close = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            open.append(i % 2 == 0 ? "{\"a\":" : "[");
            close.insert(0, i % 2 == 0 ? "}" : "]");
        }
        return open.append("1").append(close).toString();
    }

    /** Each way to parse {@code json}: String mode, Reader, InputStream, and a parser of a factory. */
    private static void forEachSource(String json, Consumer<JsonParser> check) {
        check.accept(new ChampollionJsonParser(json));
        check.accept(Json.createParser(new StringReader(json)));
        check.accept(Json.createParser(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));
        check.accept(Json.createParserFactory(Map.of()).createParser(new StringReader(json)));
    }

    private static void drain(JsonParser p) {
        while (p.hasNext()) p.next();
    }

    @Test
    void theDefaultIsFiveHundredLevels() {
        assertEquals(LIMIT, NestingLimits.DEFAULT_MAX_NESTING_DEPTH);
        assertEquals(LIMIT, NestingLimits.maxNestingDepth());
    }

    @Test
    void aDocumentOfTheMaximumDepthIsRead() {
        for (String json : new String[] {arrays(LIMIT), objects(LIMIT), mixed(LIMIT)}) {
            forEachSource(json, NestingLimitsTest::drain);
            assertEquals(json, Json.createReader(new StringReader(json)).read().toString());
        }
    }

    @Test
    void aDeeperDocumentIsRejectedWhereItGoesTooDeep() {
        for (String json : new String[] {arrays(LIMIT + 1), objects(LIMIT + 1), mixed(LIMIT + 1)}) {
            forEachSource(json, p -> {
                for (int i = 0; i < LIMIT; i++) {
                    p.next(); // START_OBJECT or START_ARRAY
                    if (p.currentEvent() == JsonParser.Event.START_OBJECT) p.next(); // KEY_NAME
                }
                var e = assertThrows(JsonParsingException.class, p::next);
                assertTrue(e.getMessage().contains(DEPTH), e::getMessage);
            });
        }
    }

    /** The object model reads a structure by recursion: the parser stops it before the stack overflows. */
    @ParameterizedTest
    @ValueSource(ints = {LIMIT + 1, 100_000, 1_000_000})
    void aVeryDeepDocumentEndsInAParsingExceptionNotAStackOverflow(int depth) {
        String json = arrays(depth);
        var structure = Json.createReader(new StringReader(json));
        assertThrows(JsonParsingException.class, structure::read);
        var array = Json.createReader(new StringReader(json));
        assertThrows(JsonParsingException.class, array::readArray);
        forEachSource(json, p -> {
            p.next();
            assertThrows(JsonParsingException.class, p::getArray);
        });
        forEachSource(json, p -> assertThrows(JsonParsingException.class, p::getValue));
        forEachSource(json, p -> assertThrows(JsonParsingException.class, () -> drain(p)));
        var deepObjects = Json.createReader(new StringReader(objects(depth)));
        assertThrows(JsonParsingException.class, deepObjects::read);
    }

    /** Only the open containers count: siblings, closed before the next opens, do not add up. */
    @Test
    void manyShallowContainersAreRead() {
        String json = "[" + (arrays(LIMIT - 1) + ",").repeat(50) + "[]]";
        JsonArray array = Json.createReader(new StringReader(json)).readArray();
        assertEquals(51, array.size());
    }

    @Test
    void aParserFactoryRaisesOrLowersTheDepth() {
        var raised = Json.createParserFactory(Map.of(DEPTH, 2000));
        assertEquals(2000, raised.getConfigInUse().get(DEPTH));
        drain(raised.createParser(new StringReader(arrays(2000))));
        var beyond = raised.createParser(new StringReader(arrays(2001)));
        assertThrows(JsonParsingException.class, () -> drain(beyond));

        var lowered = Json.createParserFactory(Map.of(DEPTH, "3"));
        drain(lowered.createParser(new StringReader(arrays(3))));
        var deep = lowered.createParser(new ByteArrayInputStream(arrays(4).getBytes(StandardCharsets.UTF_8)));
        assertThrows(JsonParsingException.class, () -> drain(deep));
        var charset = lowered.createParser(
                new ByteArrayInputStream(arrays(4).getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
        assertThrows(JsonParsingException.class, () -> drain(charset));
    }

    @Test
    void aReaderFactoryRaisesOrLowersTheDepth() {
        var raised = Json.createReaderFactory(Map.of(DEPTH, 2000));
        assertEquals(2000, raised.getConfigInUse().get(DEPTH));
        assertEquals(1, raised.createReader(new StringReader(arrays(2000))).readArray().size());
        var lowered = Json.createReaderFactory(Map.of(DEPTH, 3));
        var reader = lowered.createReader(new StringReader(objects(4)));
        assertThrows(JsonParsingException.class, reader::readObject);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "deep"})
    void aFactoryRefusesADepthThatIsNoPositiveInteger(String value) {
        Map<String, String> config = Map.of(DEPTH, value);
        assertThrows(IllegalArgumentException.class, () -> Json.createParserFactory(config));
        assertThrows(IllegalArgumentException.class, () -> Json.createReaderFactory(config));
    }

    @Test
    void aSystemPropertyRaisesOrLowersTheDepth() {
        withProperty(DEPTH, "1500", () -> {
            forEachSource(arrays(1500), NestingLimitsTest::drain);
            forEachSource(arrays(1501), p -> assertThrows(JsonParsingException.class, () -> drain(p)));
        });
        withProperty(DEPTH, "2", () -> {
            forEachSource(arrays(2), NestingLimitsTest::drain);
            forEachSource(objects(3), p -> assertThrows(JsonParsingException.class, () -> drain(p)));
        });
    }

    /** A parser kept and reset, as JSON-B keeps one, reads the property again at each document. */
    @Test
    void aResetParserReadsTheSystemPropertyAgain() {
        var parser = new ChampollionJsonParser("[]");
        drain(parser);
        withProperty(DEPTH, "2", () -> {
            parser.reset(arrays(3));
            assertThrows(JsonParsingException.class, () -> drain(parser));
            parser.reset(new StringReader(arrays(3)));
            assertThrows(JsonParsingException.class, () -> drain(parser));
        });
        parser.reset(arrays(3));
        drain(parser);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "deep", "0x10"})
    void anInvalidSystemPropertyLeavesTheDefault(String value) {
        withProperty(DEPTH, value, () -> {
            forEachSource(arrays(LIMIT), NestingLimitsTest::drain);
            forEachSource(arrays(LIMIT + 1), p -> assertThrows(JsonParsingException.class, () -> drain(p)));
        });
    }

    private static void withProperty(String name, String value, Runnable action) {
        String before = System.getProperty(name);
        System.setProperty(name, value);
        try {
            action.run();
        } finally {
            if (before == null) System.clearProperty(name);
            else System.setProperty(name, before);
        }
    }
}
