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

    /** An object of {@code size} members {@code k0, k1, ...}, each {@code member(i)}. */
    private static JsonObject wide(int size, java.util.function.IntFunction<JsonValue> member) {
        var members = new java.util.LinkedHashMap<String, JsonValue>();
        for (int i = 0; i < size; i++) members.put("k" + i, member.apply(i));
        return ChampollionJsonObject.of(members);
    }

    private static JsonObject op(String name, String from, String path) {
        var op = Json.createObjectBuilder().add("op", name).add("path", path);
        return from == null ? op.add("value", 1).build() : op.add("from", from).build();
    }

    /**
     * Each round rebuilds a wide object, then moves it one level down, where its levels are counted, and back. The
     * levels of every version stayed in the cache, with the version itself, until {@code apply} returned: 1.8 GB live
     * for a 10,000-member object and a 680 KB patch. A rebuilt container is forgotten as the operation rebuilds it.
     */
    @Test
    void theContainersAnOperationRebuildsAreForgotten() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "w", wide(1_000, Json::createValue)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 300; i++) {
            ops.add(op("replace", null, "/w/k0"));
            ops.add(op("move", "/w", "/a/w"));
            ops.add(op("move", "/a/w", "/w"));
        }
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 500);
        JsonObject result = new ChampollionJsonPatch(ops.build()).apply(doc, limits);
        assertEquals(1_000, result.getJsonObject("w").size());
        assertTrue(limits.remembered() <= 2, limits.remembered() + " containers remembered");
    }

    /** The same through a parent moved instead of the wide object, whose members are objects shared by every version. */
    @Test
    void theContainersRebuiltUnderAMovedParentAreForgotten() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "p", ChampollionJsonObject.of(Map.of("w", wide(1_000, _ -> JsonValue.EMPTY_JSON_OBJECT)))));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 300; i++) {
            ops.add(op("replace", null, "/p/w/k0"));
            ops.add(op("move", "/p", "/a/p"));
            ops.add(op("move", "/a/p", "/p"));
        }
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 500);
        JsonObject result = new ChampollionJsonPatch(ops.build()).apply(doc, limits);
        assertEquals(Json.createValue(1), result.getValue("/p/w/k0"));
        // The members of w, the same empty object, one entry; the last w and p; and the versions replaced since the
        // last sweep, which stay until then (BUG-20270101-205): the sweep comes when they weigh the floor, so they are
        // a few dozens at most, not the 600 of the rounds.
        long versionsBetweenSweeps = 2 * (PatchLimits.KnownLevels.SWEEP_FLOOR / 1_000 + 2);
        assertTrue(limits.remembered() <= 3 + versionsBetweenSweeps, limits.remembered() + " containers remembered");
    }

    /** The rounds of the tests of containers an operation drops: without a sweep, the cache kept one per round. */
    private static final int ROUNDS = 300;

    /** {@code shared} under the keys {@code p0} to {@code p<count - 1>}, then an empty object {@code q}. */
    private static JsonObject sharedUnderKeys(int count, JsonValue shared) {
        var members = new java.util.LinkedHashMap<String, JsonValue>();
        for (int i = 0; i < count; i++) members.put("p" + i, shared);
        members.put("q", JsonValue.EMPTY_JSON_OBJECT);
        return ChampollionJsonObject.of(members);
    }

    /**
     * The number of containers whose levels the cache still keeps once {@code ops} applied to {@code doc}, with sweeps
     * called for after 1,024 values walked, not {@link PatchLimits.KnownLevels#SWEEP_FLOOR}: the documents of these
     * tests are small.
     */
    private static int rememberedAfter(JsonObject doc, JsonArrayBuilder ops) {
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 500, 1_024);
        new ChampollionJsonPatch(ops.build()).apply(doc, limits);
        return limits.remembered();
    }

    /**
     * {@code w}, an array of 1,000 values, an empty {@code a}, and {@code e}, an array of {@code containers}
     * distinct arrays of one value; then {@code rounds} rounds that replace {@code w} by a new array of 1,000 values,
     * whose levels are counted, move it one level down and back. Each round so walks 1,000 values. Returns the number
     * of sweeps.
     */
    private static int sweepsOver(int containers, int rounds) {
        var many = new java.util.ArrayList<JsonValue>(containers);
        for (int i = 0; i < containers; i++) many.add(ChampollionJsonArray.of(java.util.List.of(JsonValue.TRUE)));
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "w", ChampollionJsonArray.of(java.util.Collections.nCopies(1_000, JsonValue.TRUE)),
                "e", ChampollionJsonArray.of(many)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < rounds; i++) {
            ops.add(Json.createObjectBuilder().add("op", "replace").add("path", "/w")
                    .add("value", ChampollionJsonArray.of(java.util.Collections.nCopies(1_000, JsonValue.TRUE))));
            ops.add(op("move", "/w", "/a/w"));
            ops.add(op("move", "/a/w", "/w"));
        }
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 500);
        new ChampollionJsonPatch(ops.build()).apply(doc, limits);
        return limits.sweeps();
    }

    /**
     * A patch that walks fewer values than the floor never sweeps: the first sweep, called for after 1,024 values,
     * went through a whole document of a million containers for a patch of two kilobytes.
     */
    @Test
    void aSmallPatchDoesNotSweepALargeDocument() {
        assertEquals(0, sweepsOver(100_000, 20));
    }

    /**
     * A sweep weighs each container it goes through more than one value: it costs 15 to 50 times more time per value
     * than the walk that calls for it. Weighed one value each, the 100,000 containers of the document called for four
     * sweeps in 1,000 rounds; weighed as they cost, the walks of 1,000 rounds do not call for a second one.
     */
    @Test
    void sweepsAreWeighedAsTheyCost() {
        assertEquals(1, sweepsOver(100_000, 1_000));
    }

    /**
     * Each round rebuilds the wide object under one key, moves the new version into {@code q}, where its levels are
     * counted, then removes it. The remove rebuilds the document and {@code q}, not the version it drops, so its count
     * stayed in the cache with it until {@code apply} returned: 133 MB for 300 rounds over an object of 10,000
     * members, an {@code OutOfMemoryError} under {@code -Xmx256m} for 1,000. A sweep keeps what the document holds.
     */
    @Test
    void aContainerRemovedFromTheDocumentIsForgotten() {
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < ROUNDS; i++) {
            ops.add(op("add", null, "/p" + i + "/x"));
            ops.add(op("move", "/p" + i, "/q/t"));
            ops.add(op("remove", null, "/q/t"));
        }
        int remembered = rememberedAfter(sharedUnderKeys(ROUNDS, wide(2_000, Json::createValue)), ops);
        assertTrue(remembered <= 3, remembered + " containers remembered");
    }

    /** The same when a replace drops the version. */
    @Test
    void aContainerReplacedInTheDocumentIsForgotten() {
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < ROUNDS; i++) {
            ops.add(op("add", null, "/p" + i + "/x"));
            ops.add(op("move", "/p" + i, "/q/t"));
            ops.add(op("replace", null, "/q/t"));
        }
        int remembered = rememberedAfter(sharedUnderKeys(ROUNDS, wide(2_000, Json::createValue)), ops);
        assertTrue(remembered <= 3, remembered + " containers remembered");
    }

    /**
     * The same when the version is dropped with its parent, which no walk counted: {@code q}, rebuilt around it by
     * the move, is removed, then added back empty.
     */
    @Test
    void aContainerDroppedWithItsParentIsForgotten() {
        JsonObject addQ = Json.createObjectBuilder().add("op", "add").add("path", "/q")
                .add("value", JsonValue.EMPTY_JSON_OBJECT).build();
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < ROUNDS; i++) {
            ops.add(op("add", null, "/p" + i + "/x"));
            ops.add(op("move", "/p" + i, "/q/t"));
            ops.add(op("remove", null, "/q"));
            ops.add(addQ);
        }
        int remembered = rememberedAfter(sharedUnderKeys(ROUNDS, wide(2_000, Json::createValue)), ops);
        assertTrue(remembered <= 3, remembered + " containers remembered");
    }

    /**
     * The same when a replace of the whole document drops the version: each round puts back the same document, built
     * in memory, rebuilds its wide object and moves it one level down, where its levels are counted.
     */
    @Test
    void aContainerDroppedWithTheWholeDocumentIsForgotten() {
        JsonObject start = sharedUnderKeys(1, wide(2_000, Json::createValue));
        JsonValue replaceAll = ChampollionJsonObject.of(Map.of("op", Json.createValue("replace"),
                "path", Json.createValue(""), "value", start));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < ROUNDS; i++) {
            ops.add(replaceAll);
            ops.add(op("add", null, "/p0/x"));
            ops.add(op("move", "/p0", "/q/t"));
        }
        int remembered = rememberedAfter(JsonValue.EMPTY_JSON_OBJECT, ops);
        assertTrue(remembered <= 3, remembered + " containers remembered");
    }

    /**
     * A scalar adds no level: in a document built in memory deeper than the limit, a scalar may go anywhere, and may
     * replace a container, as before the nesting check. A container still may not go past the limit.
     */
    @Test
    void aScalarIsNeverRefused() {
        JsonValue deep = JsonValue.EMPTY_JSON_OBJECT;
        for (int i = 0; i < 599; i++) deep = Json.createObjectBuilder().add("a", deep).build();
        JsonObject doc = Json.createObjectBuilder(((JsonObject) deep)).add("s", 5).build();
        String bottom = "/a".repeat(599);
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\"" + bottom
                + "/n\",\"value\":1},{\"op\":\"move\",\"from\":\"/s\",\"path\":\"" + bottom + "/s\"},"
                + "{\"op\":\"replace\",\"path\":\"" + bottom + "\",\"value\":2}]"));
        JsonObject result = patch.apply(doc);
        assertEquals(Json.createValue(2), result.getValue(bottom));
        var container = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\"" + bottom
                + "/n\",\"value\":[]}]"));
        assertThrows(JsonException.class, () -> container.apply(doc));
    }

    /** A pointer holds 10,000 reference tokens at most: it took 10,001. */
    @Test
    void aPointerHoldsTenThousandTokensAtMost() {
        JsonObject doc = JsonValue.EMPTY_JSON_OBJECT;
        var atTheLimit = new ChampollionJsonPointer("/a".repeat(10_000));
        assertEquals(10_000, atTheLimit.tokenCount());
        assertEquals("Member 'a' not found",
                assertThrows(JsonException.class, () -> atTheLimit.getValue(doc)).getMessage());
        var past = new ChampollionJsonPointer("/a".repeat(10_001));
        assertTrue(assertThrows(JsonException.class, () -> past.getValue(doc)).getMessage().contains("too deep"));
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
