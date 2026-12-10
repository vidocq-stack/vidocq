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
package io.vidocq.champollion.jsonp.internal;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-63: a JSON Patch builds a document deeper than the parser's nesting limit, so that applying it, or
 * printing or comparing its result, overflows the stack. An operation may not put a value deeper than the limit,
 * unless the value already sat that deep where it comes from; the pointer mutates without recursion.
 */
class PatchNestingLimitTest {

    private static final String DEPTH = NestingLimits.MAX_NESTING_DEPTH;

    private static JsonStructure read(String s) {
        try (var r = Json.createReader(new StringReader(s))) {
            return r.read();
        }
    }

    /** {@code depth} objects, one in the other, the innermost empty: {@code {"a":{"a":{}}}}. */
    private static String objects(int depth) {
        return "{\"a\":".repeat(depth - 1) + "{}" + "}".repeat(depth - 1);
    }

    /** The pointer of the innermost object of {@link #objects(int)}, then {@code last}. */
    private static String innermost(int depth, String last) {
        return "/a".repeat(depth - 1) + last;
    }

    /**
     * Copies of the whole document into its innermost object, {@code count} times: each doubles the depth, while the
     * patch stays a few kilobytes long and three levels deep, and the copied text stays under the copy limit.
     */
    private static ChampollionJsonPatch doublingCopies(int depth, int count) {
        JsonArrayBuilder ops = Json.createArrayBuilder();
        String chain = "/a".repeat(depth - 1);
        var path = new StringBuilder(chain);
        for (int i = 0; i < count; i++) {
            ops.add(Json.createObjectBuilder().add("op", "copy").add("from", "").add("path", path + "/b"));
            path.append("/b").append(chain);
        }
        return new ChampollionJsonPatch(ops.build());
    }

    @Test
    void copiesThatDoubleTheDepthAreRefusedPastTheLimit() {
        JsonStructure doc = read(objects(400));
        var patch = doublingCopies(400, 4);
        // Before the limit, the result was 6,400 levels deep: apply, toString or equals overflowed the stack.
        var e = assertThrows(JsonException.class, () -> patch.apply(doc));
        assertTrue(e.getMessage().contains("500") && e.getMessage().contains(DEPTH), e.getMessage());
    }

    @Test
    void aCopyUpToTheLimitApplies() {
        // 250 + 250 levels: exactly the limit.
        JsonObject result = doublingCopies(250, 1).apply((JsonObject) read(objects(250)));
        assertEquals(objects(250), result.getValue(innermost(250, "/b")).toString());
        var past = doublingCopies(251, 1);
        JsonStructure doc = read(objects(251));
        assertThrows(JsonException.class, () -> past.apply(doc));
    }

    @Test
    void theSystemPropertyMovesTheLimit() {
        JsonStructure doc = read(objects(250));
        var patch = doublingCopies(250, 1);
        withProperty(DEPTH, "499", () -> assertThrows(JsonException.class, () -> patch.apply(doc)));
        withProperty(DEPTH, "600", () -> {
            JsonObject twice = doublingCopies(300, 1).apply((JsonObject) read(objects(300)));
            assertEquals(objects(300), twice.getValue(innermost(300, "/b")).toString());
        });
    }

    @Test
    void addsThatStackValuesPastTheLimitAreRefused() {
        // Each add puts a value of 300 levels at the bottom of the one before it.
        String value = objects(300);
        JsonStructure doc = read("{}");
        var first = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\"/v\",\"value\":" + value + "}]"));
        JsonStructure once = first.apply(doc);
        var second = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\"/v"
                + innermost(300, "/b") + "\",\"value\":" + value + "}]"));
        assertThrows(JsonException.class, () -> second.apply(once));
        var replace = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"replace\",\"path\":\"/v"
                + innermost(300, "") + "\",\"value\":" + value + "}]"));
        assertThrows(JsonException.class, () -> replace.apply(once));
    }

    @Test
    void aMoveDeeperThanTheLimitIsRefused() {
        // Two chains of 300 levels: the second moved to the bottom of the first would make 601.
        JsonObject doc = Json.createObjectBuilder()
                .add("x", read(objects(300)))
                .add("y", read(objects(300)))
                .build();
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"move\",\"from\":\"/y\",\"path\":\"/x"
                + innermost(300, "/b") + "\"}]"));
        assertThrows(JsonException.class, () -> patch.apply(doc));
    }

    @Test
    void aValueThatSatAsDeepAlreadyMovesAndCopies() {
        // A document built in memory may be deeper than the limit: what it holds may move up, or across.
        JsonValue deep = JsonValue.EMPTY_JSON_ARRAY;
        for (int i = 0; i < 2_000; i++) deep = Json.createArrayBuilder().add(deep).build();
        JsonObject doc = Json.createObjectBuilder().add("d", deep).add("e", JsonValue.EMPTY_JSON_OBJECT).build();
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"copy\",\"from\":\"/d\",\"path\":\"/c\"},"
                + "{\"op\":\"move\",\"from\":\"/d/0\",\"path\":\"/e/f\"}]"));
        JsonObject result = patch.apply(doc);
        assertSame(deep, result.get("c"));
        var deeper = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"copy\",\"from\":\"/d\",\"path\":\"/e/f\"}]"));
        assertThrows(JsonException.class, () -> deeper.apply(doc));
    }

    @Test
    void scalarsAndShallowValuesAreNotLimited() {
        JsonStructure doc = read(objects(500));
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\""
                + innermost(500, "/n") + "\",\"value\":1},{\"op\":\"copy\",\"from\":\"" + innermost(500, "/n")
                + "\",\"path\":\"" + innermost(500, "/m") + "\"}]"));
        JsonObject result = patch.apply((JsonObject) doc);
        assertEquals(Json.createValue(1), result.getValue(innermost(500, "/m")));
        var tooDeep = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\""
                + innermost(500, "/n") + "\",\"value\":[]}]"));
        assertThrows(JsonException.class, () -> tooDeep.apply(doc));
    }

    /** An array of {@code size} scalars that count each time a walk asks their type. */
    private static JsonArray countedArray(int size, AtomicInteger visits) {
        JsonValue counted = () -> {
            visits.incrementAndGet();
            return JsonValue.ValueType.NULL;
        };
        return ChampollionJsonArray.of(Collections.nCopies(size, counted));
    }

    /**
     * A value moved one level down and back up again and again is the same instance: its levels are counted once per
     * {@code apply}, not at each move. A patch of 2,000 such pairs walked an array of 100,000 values 2,000 times.
     */
    @Test
    void aValueMovedBackAndForthIsWalkedOnce() {
        var visits = new AtomicInteger();
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "x", countedArray(10_000, visits)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 200; i++) {
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/x").add("path", "/a/x"));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/a/x").add("path", "/x"));
        }
        var patch = new ChampollionJsonPatch(ops.build());
        visits.set(0);
        JsonObject result = patch.apply(doc);
        assertSame(doc.get("x"), result.get("x"));
        assertTrue(visits.get() <= 10_000, visits.get() + " values visited");
    }

    /** A container rebuilt around the moved value is walked, not the value it still holds. */
    @Test
    void aContainerRebuiltAroundAWalkedValueDoesNotWalkItAgain() {
        var visits = new AtomicInteger();
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "b", JsonValue.EMPTY_JSON_OBJECT, "x", countedArray(10_000, visits)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/x").add("path", "/a/x"));
        for (int i = 0; i < 100; i++) {
            ops.add(Json.createObjectBuilder().add("op", "add").add("path", "/a/k").add("value", i));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/a").add("path", "/b/a"));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/b/a").add("path", "/a"));
        }
        var patch = new ChampollionJsonPatch(ops.build());
        visits.set(0);
        JsonObject result = patch.apply(doc);
        assertEquals(Json.createValue(99), result.getValue("/a/k"));
        assertTrue(visits.get() <= 10_000, visits.get() + " values visited");
    }

    /**
     * The pointer walks down and builds the new containers back up without recursion: a pointer of thousands of
     * tokens into a document built in memory mutates on a small stack.
     */
    @Test
    void aLongPointerMutatesWithoutRecursion() throws InterruptedException {
        int depth = 9_000;
        JsonValue doc = JsonValue.EMPTY_JSON_OBJECT;
        for (int i = 0; i < depth; i++) doc = Json.createObjectBuilder().add("a", doc).build();
        JsonObject root = (JsonObject) doc;
        String path = "/a".repeat(depth) + "/n";
        var outcome = new AtomicReference<Object>();
        Thread small = new Thread(null, () -> {
            try {
                var pointer = new ChampollionJsonPointer(path);
                JsonObject added = pointer.add(root, Json.createValue(7));
                JsonObject replaced = pointer.replace(added, Json.createValue(8));
                JsonObject removed = pointer.remove(replaced);
                outcome.set(new JsonValue[] {added.getValue(path), replaced.getValue(path),
                        Json.createValue(new ChampollionJsonPointer(path).containsValue(removed) ? 1 : 0)});
            } catch (Throwable t) {
                outcome.set(t);
            }
        }, "small-stack", 256 * 1024);
        small.start();
        small.join();
        Object result = outcome.get();
        if (result instanceof Throwable t) throw new AssertionError(t);
        JsonValue[] values = (JsonValue[]) result;
        assertEquals(Json.createValue(7), values[0]);
        assertEquals(Json.createValue(8), values[1]);
        assertEquals(Json.createValue(0), values[2]);
    }

    @Test
    void theMutationErrorsAreUnchanged() {
        JsonObject doc = (JsonObject) read("{\"o\":{\"k\":1},\"a\":[1,2],\"s\":\"x\"}");
        var missingMember = new ChampollionJsonPointer("/z/y");
        assertEquals("Member 'z' not found",
                assertThrows(JsonException.class, () -> missingMember.add(doc, JsonValue.TRUE)).getMessage());
        var pastTheArray = new ChampollionJsonPointer("/a/2/y");
        assertEquals("Array index out of bounds: 2",
                assertThrows(JsonException.class, () -> pastTheArray.add(doc, JsonValue.TRUE)).getMessage());
        var intoAString = new ChampollionJsonPointer("/s/y");
        assertEquals("Cannot navigate into non-structural value",
                assertThrows(JsonException.class, () -> intoAString.add(doc, JsonValue.TRUE)).getMessage());
        JsonObject inArray = new ChampollionJsonPointer("/a/1").replace(doc, JsonValue.TRUE);
        assertEquals(read("[1,true]"), inArray.get("a"));
        JsonObject inObject = new ChampollionJsonPointer("/o/k").remove(doc);
        assertEquals(JsonValue.EMPTY_JSON_OBJECT, inObject.get("o"));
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
