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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-65: each {@code add}, {@code replace} or {@code remove} of a JSON Patch copied the containers it changed,
 * so a patch cost its operations times the width of those containers: 50,000 adds to an array of 100,000 values took
 * about 200 s. A patch now changes, in place, copies of the containers it changes that only it holds, each copied
 * once per {@code apply}, and makes them immutable when it returns.
 */
class PatchCostTest {

    private static JsonStructure read(String s) {
        try (var r = Json.createReader(new StringReader(s))) {
            return r.read();
        }
    }

    private static JsonObject op(String name, String path, JsonValue value) {
        var op = Json.createObjectBuilder().add("op", name).add("path", path);
        return value == null ? op.build() : op.add("value", value).build();
    }

    private static JsonArray numbers(int size) {
        var values = new ArrayList<JsonValue>(size);
        for (int i = 0; i < size; i++) values.add(Json.createValue(i));
        return ChampollionJsonArray.of(values);
    }

    private static JsonObject members(int size) {
        var values = new LinkedHashMap<String, JsonValue>();
        for (int i = 0; i < size; i++) values.put("k" + i, Json.createValue(i));
        return ChampollionJsonObject.of(values);
    }

    /** The references one apply of {@code ops} to {@code doc} copies, into containers it changes or it returns. */
    private static long copiedBy(JsonObject doc, JsonArrayBuilder ops) {
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 500);
        new ChampollionJsonPatch(ops.build()).apply(doc, limits);
        return limits.copied();
    }

    @Test
    void addsToAWideArrayCopyItOnce() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("x", numbers(100_000)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 5_000; i++) ops.add(op("add", "/x/-", Json.createValue(i)));
        long copied = copiedBy(doc, ops);
        // One copy of the array to change, one to return: 205,000 and a few; 5,000 copies of it before.
        assertTrue(copied <= 2L * 105_000 + 10, copied + " references copied");
    }

    @Test
    void replacesAndRemovesInAWideObjectCopyItOnce() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("o", members(50_000)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 2_000; i++) {
            ops.add(op("replace", "/o/k" + i, Json.createValue(-i)));
            ops.add(op("remove", "/o/k" + (i + 10_000), null));
        }
        long copied = copiedBy(doc, ops);
        assertTrue(copied <= 2L * 50_000 + 10, copied + " references copied");
    }

    /** The shape of the report, timed with a wide margin: tens of seconds before, a fraction of a second now. */
    @Test
    void theReportedPatchAppliesInLinearTime() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("x", numbers(100_000), "o", members(50_000)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 50_000; i++) ops.add(op("add", "/x/-", Json.createValue(i)));
        for (int i = 0; i < 20_000; i++) ops.add(op("replace", "/o/k" + i, JsonValue.TRUE));
        var patch = new ChampollionJsonPatch(ops.build());
        JsonObject result = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> patch.apply(doc));
        assertEquals(150_000, result.getJsonArray("x").size());
        assertEquals(JsonValue.TRUE, result.getJsonObject("o").get("k19999"));
    }

    /** A wide array of scalars that counts each time a walk asks the type of one. */
    private static JsonArray countedArray(int size, java.util.concurrent.atomic.AtomicInteger visits) {
        JsonValue counted = () -> {
            visits.incrementAndGet();
            return JsonValue.ValueType.NULL;
        };
        return ChampollionJsonArray.of(java.util.Collections.nCopies(size, counted));
    }

    /**
     * A container changed in place keeps the levels counted for it when the change tells them: each round below
     * changed a wide array, then moved it one level down, where its levels are checked, and walked it whole again.
     */
    @Test
    void aContainerChangedInPlaceIsNotWalkedAgain() {
        var visits = new java.util.concurrent.atomic.AtomicInteger();
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "w", countedArray(10_000, visits)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 200; i++) {
            ops.add(op("replace", "/w/" + i, Json.createValue(i)));
            ops.add(op("add", "/w/-", Json.createValue(i)));
            ops.add(op("remove", "/w/0", null));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/w").add("path", "/a/w"));
            ops.add(op("add", "/a/w/-", JsonValue.EMPTY_JSON_ARRAY));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/a/w").add("path", "/w"));
        }
        var patch = new ChampollionJsonPatch(ops.build());
        visits.set(0);
        JsonObject result = patch.apply(doc);
        assertEquals(10_200, result.getJsonArray("w").size());
        // One walk of the array: 10,000 values; 200 walks before.
        assertTrue(visits.get() <= 10_000, visits.get() + " values visited");
    }

    /**
     * A wide container keeps its levels when a child among its deepest gets shallower and another child is as deep
     * (BUG-20261211-33): each round below took the deepest value out of one item, then moved the array one level down,
     * where its levels are checked, and walked it whole again: 6 to 11 s for 5,000 rounds over 100,000 items.
     */
    @Test
    void aWideContainerWhoseDeepestChildGetsShallowerIsNotWalkedAgain() {
        var visits = new java.util.concurrent.atomic.AtomicInteger();
        var items = new ArrayList<JsonValue>();
        for (int i = 0; i < 300; i++) {
            JsonValue inner = ChampollionJsonArray.of(List.of(Json.createValue(i)));
            items.add(ChampollionJsonArray.of(List.of(inner, Json.createValue(i))));
        }
        items.addAll(countedArray(10_000, visits));
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "w", ChampollionJsonArray.of(items)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 200; i++) {
            ops.add(op("remove", "/w/" + i + "/0", null));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/w").add("path", "/a/w"));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/a/w").add("path", "/w"));
        }
        var patch = new ChampollionJsonPatch(ops.build());
        visits.set(0);
        JsonObject result = patch.apply(doc);
        assertEquals(10_300, result.getJsonArray("w").size());
        assertEquals(1, result.getJsonArray("w").getJsonArray(199).size());
        // One walk of the array: 10,000 values; 200 walks before.
        assertTrue(visits.get() <= 10_000, visits.get() + " values visited");
    }

    /**
     * A wide container whose only deepest child leaves keeps its levels: they are those of the child it still holds
     * as deep as it can tell, and the next check of a move one level down does not walk the container again. Each
     * round below took the one nested array out of the wide array and put it back, then moved the wide array one
     * level down and back, where its levels are checked.
     */
    @Test
    void aWideContainerWhoseOnlyDeepestChildLeavesIsNotWalkedAgain() {
        var visits = new java.util.concurrent.atomic.AtomicInteger();
        var items = new ArrayList<JsonValue>(countedArray(10_000, visits));
        items.add(ChampollionJsonArray.of(List.of(Json.createValue(0))));
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT,
                "w", ChampollionJsonArray.of(items)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 200; i++) {
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/w/10000").add("path", "/w/-"));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/w").add("path", "/a/w"));
            ops.add(Json.createObjectBuilder().add("op", "move").add("from", "/a/w").add("path", "/w"));
        }
        var patch = new ChampollionJsonPatch(ops.build());
        visits.set(0);
        JsonObject result = patch.apply(doc);
        assertEquals(10_001, result.getJsonArray("w").size());
        assertEquals(read("[0]"), result.getJsonArray("w").get(10_000));
        // Two walks of the array at most, 10,000 values each: its levels, then its count once the child left.
        // It was walked 200 times before.
        assertTrue(visits.get() <= 20_000, visits.get() + " values visited");
    }

    /**
     * The levels of a wide container stay told, whatever the order in which its children get shallower or leave:
     * one child at each of several levels is taken out from the deepest down, and put back from the shallowest up,
     * with the levels checked against a count made afresh.
     */
    @Test
    void theLevelsOfAWideContainerFollowItsChildrenWhenTheyLeaveOneByOne() {
        var items = new ArrayList<JsonValue>(numbers(100).getValuesAs(JsonValue.class));
        JsonValue nested = JsonValue.EMPTY_JSON_ARRAY;
        for (int level = 1; level <= 6; level++) {
            items.add(nested);
            nested = Json.createArrayBuilder().add(nested).build();
        }
        JsonObject doc = ChampollionJsonObject.of(Map.of("w", ChampollionJsonArray.of(items)));
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 50);
        var patch = new ChampollionJsonPatch(JsonValue.EMPTY_JSON_ARRAY);
        JsonStructure current = doc;
        // The levels of the array are walked, then each child leaves, the deepest first.
        PatchLimits.levels(current, 50, limits.knownLevels());
        for (int index = 105; index >= 100; index--) {
            current = patch.applyOne(current, op("remove", "/w/" + index, null), limits);
            assertLevelsKept(current, "/w", limits);
        }
        for (int level = 1; level <= 6; level++) {
            JsonValue child = level == 1 ? JsonValue.EMPTY_JSON_ARRAY : nestedTo(level);
            current = patch.applyOne(current, op("add", "/w/-", child), limits);
            assertLevelsKept(current, "/w", limits);
        }
    }

    private static JsonValue nestedTo(int levels) {
        JsonValue nested = JsonValue.EMPTY_JSON_ARRAY;
        for (int i = 1; i < levels; i++) nested = Json.createArrayBuilder().add(nested).build();
        return nested;
    }

    /** The levels kept for the container at {@code pointer}, when kept, are its levels counted afresh. */
    private static void assertLevelsKept(JsonStructure document, String pointer, ChampollionJsonPatch.ApplyLimits limits) {
        JsonValue container = new ChampollionJsonPointer(pointer).getValue(document);
        Integer kept = limits.knownLevels().get(container);
        assertNotNull(kept, () -> "levels forgotten for " + pointer);
        assertEquals(PatchLimits.levels(container, 50, freshLevels()), kept, container::toString);
    }

    /**
     * Random patches with containers moved, copied and added at random levels, under a small nesting limit: each is
     * refused, or applied, exactly when its operations applied one by one, each checked against the levels of its
     * value counted afresh, are. The levels the patch keeps for the containers it changes in place are their levels.
     */
    @Test
    void theNestingChecksOfAPatchMatchLevelsCountedAfresh() {
        var random = new java.util.Random(20261212L);
        int refused = 0;
        int applied = 0;
        for (int round = 0; round < 20_000; round++) {
            int maxDepth = 4 + random.nextInt(4);
            JsonStructure doc = (JsonStructure) randomContainer(random, 4);
            var ops = new ArrayList<JsonValue>();
            JsonStructure expected = doc;
            boolean fails = false;
            int length = 1 + random.nextInt(6);
            for (int i = 0; i < length && !fails; i++) {
                JsonObject op = randomOp(random, expected, NESTING_OPS);
                ops.add(op);
                try {
                    expected = oneByOneChecked(expected, op, maxDepth);
                } catch (JsonException _) {
                    fails = true;
                }
            }
            var patch = new ChampollionJsonPatch(ChampollionJsonArray.of(ops));
            var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, maxDepth, 16);
            if (fails) {
                assertThrows(JsonException.class, () -> patch.apply(doc, limits), ops::toString);
                refused++;
            } else {
                assertEquals(expected, patch.apply(doc, limits), ops::toString);
                applied++;
            }
        }
        assertTrue(refused > 3_000 && applied > 2_000, refused + " refused, " + applied + " applied");
    }

    /**
     * The levels kept for each container of the document, after each operation of random patches, are its levels
     * counted afresh, and the deepest children kept for it are no more than it has (BUG-20261211-33).
     */
    @Test
    void theLevelsKeptAfterEachOperationAreTheLevelsCountedAfresh() {
        var random = new java.util.Random(20261213L);
        var patch = new ChampollionJsonPatch(JsonValue.EMPTY_JSON_ARRAY);
        int checked = 0;
        for (int round = 0; round < 20_000; round++) {
            int cap = 3 + random.nextInt(6);
            JsonStructure current = (JsonStructure) randomContainer(random, 5);
            var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, cap, 16);
            PatchLimits.levels(current, cap, limits.knownLevels());
            for (int i = 0; i < 12; i++) {
                JsonObject op = randomOp(random, current, NESTING_OPS);
                try {
                    current = patch.applyOne(current, op, limits);
                } catch (JsonException _) {
                    break;
                }
                limits.sweep(current);
                checked += checkKnownLevels(current, limits.knownLevels(), cap);
            }
        }
        assertTrue(checked > 40_000, checked + " containers checked");
    }

    /** Checks the levels kept for each container of {@code document}; returns the number of containers checked. */
    private static int checkKnownLevels(JsonStructure document, PatchLimits.KnownLevels known, int cap) {
        int checked = 0;
        var pending = new java.util.ArrayDeque<JsonValue>();
        pending.push(document);
        while (!pending.isEmpty()) {
            JsonValue container = pending.pop();
            Collection<JsonValue> children = container instanceof JsonObject o ? o.values() : (JsonArray) container;
            for (JsonValue child : children) {
                if (child instanceof JsonStructure) pending.push(child);
            }
            Integer kept = known.get(container);
            if (kept == null) continue;
            int levels = PatchLimits.levels(container, cap, freshLevels());
            assertEquals(levels, kept, container::toString);
            long deepest = children.stream()
                    .filter(c -> PatchLimits.levels(c, cap, freshLevels()) >= levels - 1).count();
            assertTrue(known.deepest(container) <= deepest, container::toString);
            checked++;
        }
        return checked;
    }

    private static PatchLimits.KnownLevels freshLevels() {
        return new PatchLimits.KnownLevels(PatchLimits.KnownLevels.SWEEP_FLOOR);
    }

    /** {@link #oneByOne}, with the nesting check of {@code apply} made on levels counted afresh. */
    private static JsonStructure oneByOneChecked(JsonStructure doc, JsonObject op, int maxDepth) {
        String name = op.getString("op");
        var path = new ChampollionJsonPointer(op.getString("path"));
        JsonValue value = switch (name) {
            case "add", "replace" -> op.get("value");
            case "move", "copy" -> new ChampollionJsonPointer(op.getString("from")).getValue(doc);
            default -> null;
        };
        if (value != null) {
            int source = name.equals("move") || name.equals("copy")
                    ? new ChampollionJsonPointer(op.getString("from")).tokenCount() : 2;
            int level = path.tokenCount();
            int inserted = level > source
                    ? PatchLimits.levels(value, maxDepth, freshLevels()) : 0;
            if (inserted > 0 && inserted > maxDepth - level) throw new JsonException("too deep");
        }
        return oneByOne(doc, op);
    }

    /** The levels kept for a container changed in place are its levels: a deep value added is still refused. */
    @Test
    void theLevelsKeptForAChangedContainerStillRefuseTooDeep() {
        // 299 levels, which a copy may put at level 2 under a limit of 301.
        JsonValue deep = JsonValue.EMPTY_JSON_ARRAY;
        for (int i = 0; i < 298; i++) deep = Json.createArrayBuilder().add(deep).build();
        JsonObject doc = ChampollionJsonObject.of(Map.of("a", JsonValue.EMPTY_JSON_OBJECT, "d", deep,
                "w", ChampollionJsonArray.of(List.of(JsonValue.TRUE))));
        JsonArray ops = ChampollionJsonArray.of(List.of(
                // w is walked at level 2: one level.
                Json.createObjectBuilder().add("op", "move").add("from", "/w").add("path", "/a/w").build(),
                Json.createObjectBuilder().add("op", "move").add("from", "/a/w").add("path", "/w").build(),
                // w now holds 300 levels, and may not go to level 2.
                Json.createObjectBuilder().add("op", "copy").add("from", "/d").add("path", "/w/-").build(),
                Json.createObjectBuilder().add("op", "move").add("from", "/w").add("path", "/a/w").build()));
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 301);
        var patch = new ChampollionJsonPatch(ops);
        var e = assertThrows(JsonException.class, () -> patch.apply(doc, limits));
        assertTrue(e.getMessage().contains("at /a/w nests"), e.getMessage());
    }

    @Test
    void theTargetIsNeverChanged() {
        JsonObject doc = (JsonObject) read("{\"a\":{\"b\":[1,2,{\"c\":3}]},\"d\":[4]}");
        String before = doc.toString();
        JsonArray ops = (JsonArray) read("[{\"op\":\"add\",\"path\":\"/a/b/2/e\",\"value\":5},"
                + "{\"op\":\"remove\",\"path\":\"/a/b/0\"},{\"op\":\"replace\",\"path\":\"/d/0\",\"value\":6},"
                + "{\"op\":\"move\",\"from\":\"/a/b\",\"path\":\"/d/-\"},{\"op\":\"add\",\"path\":\"/d/1/0\",\"value\":7}]");
        JsonObject result = new ChampollionJsonPatch(ops).apply(doc);
        assertEquals(before, doc.toString());
        assertEquals(read("{\"a\":{},\"d\":[6,[7,2,{\"c\":3,\"e\":5}]]}"), result);
        // A patch that fails after changing the document leaves the target as it was.
        JsonArray failing = (JsonArray) read("[{\"op\":\"add\",\"path\":\"/a/b/-\",\"value\":8},"
                + "{\"op\":\"remove\",\"path\":\"/missing\"}]");
        var patch = new ChampollionJsonPatch(failing);
        assertThrows(JsonException.class, () -> patch.apply(doc));
        assertEquals(before, doc.toString());
    }

    /** A copy holds the value as it was copied: later operations on either side do not reach the other. */
    @Test
    void aCopyDoesNotShareWhatThePatchChangesLater() {
        JsonObject doc = (JsonObject) read("{\"a\":{\"in\":[1]}}");
        JsonArray ops = (JsonArray) read("[{\"op\":\"add\",\"path\":\"/a/in/-\",\"value\":2},"
                + "{\"op\":\"copy\",\"from\":\"/a\",\"path\":\"/b\"},"
                + "{\"op\":\"add\",\"path\":\"/a/in/-\",\"value\":3},{\"op\":\"add\",\"path\":\"/a/x\",\"value\":0},"
                + "{\"op\":\"add\",\"path\":\"/b/in/-\",\"value\":4},{\"op\":\"remove\",\"path\":\"/b/in/0\"}]");
        JsonObject result = new ChampollionJsonPatch(ops).apply(doc);
        assertEquals(read("{\"a\":{\"in\":[1,2,3],\"x\":0},\"b\":{\"in\":[2,4]}}"), result);
    }

    /** A value moved, then changed, then tested, carries every change; the containers returned are immutable. */
    @Test
    void aMovedValueKeepsItsChangesAndTheResultIsImmutable() {
        JsonObject doc = (JsonObject) read("{\"a\":{\"l\":[1]},\"b\":{}}");
        JsonArray ops = (JsonArray) read("[{\"op\":\"add\",\"path\":\"/a/l/-\",\"value\":2},"
                + "{\"op\":\"move\",\"from\":\"/a\",\"path\":\"/b/a\"},{\"op\":\"add\",\"path\":\"/b/a/l/0\",\"value\":0},"
                + "{\"op\":\"test\",\"path\":\"/b/a\",\"value\":{\"l\":[0,1,2]}},"
                + "{\"op\":\"copy\",\"from\":\"/b/a/l\",\"path\":\"/c\"}]");
        JsonObject result = new ChampollionJsonPatch(ops).apply(doc);
        assertEquals(read("{\"b\":{\"a\":{\"l\":[0,1,2]}},\"c\":[0,1,2]}"), result);
        JsonArray list = (JsonArray) result.getValue("/b/a/l");
        assertThrows(UnsupportedOperationException.class, () -> list.add(JsonValue.NULL));
        List<JsonValue> items = list.getValuesAs(JsonValue.class);
        assertThrows(UnsupportedOperationException.class, items::clear);
        JsonObject inner = (JsonObject) result.getValue("/b/a");
        assertThrows(UnsupportedOperationException.class, () -> inner.put("k", JsonValue.NULL));
        Set<Map.Entry<String, JsonValue>> entries = result.entrySet();
        assertThrows(UnsupportedOperationException.class, entries::clear);
    }

    /** What the patch does not change is shared with the target, as before. */
    @Test
    void whatThePatchDoesNotChangeIsShared() {
        JsonObject doc = (JsonObject) read("{\"keep\":{\"deep\":[1]},\"x\":[]}");
        JsonObject result = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\"/x/-\",\"value\":1}]"))
                .apply(doc);
        assertSame(doc.get("keep"), result.get("keep"));
        JsonObject tested = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"test\",\"path\":\"/x\",\"value\":[]}]"))
                .apply(doc);
        assertSame(doc, tested);
    }

    /** A pointer into an object looks its member up by key: the lookup walked the members one by one. */
    @Test
    void aMemberIsLookedUpByKey() {
        JsonObject wide = members(200_000);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (int i = 0; i < 200_000; i++) {
                assertEquals(Json.createValue(i), wide.get("k" + i));
                assertTrue(wide.containsKey("k" + i));
            }
        });
        assertFalse(wide.containsKey("absent"));
        Object notAKey = 42;
        assertNull(wide.get(notAKey));
    }

    /**
     * The {@code test} operation compares without recursion: two values built in memory deeper than the limit
     * overflowed a small stack.
     */
    @Test
    void theTestOperationComparesDeepValuesOnASmallStack() throws InterruptedException {
        JsonValue left = JsonValue.EMPTY_JSON_ARRAY;
        JsonValue right = JsonValue.EMPTY_JSON_ARRAY;
        for (int i = 0; i < 50_000; i++) {
            left = Json.createArrayBuilder().add(left).build();
            right = Json.createArrayBuilder().add(right).build();
        }
        JsonObject doc = ChampollionJsonObject.of(Map.of("v", left));
        JsonArray equal = ChampollionJsonArray.of(List.of(ChampollionJsonObject.of(Map.of("op", Json.createValue("test"),
                "path", Json.createValue("/v"), "value", right))));
        JsonValue other = Json.createArrayBuilder().add(Json.createObjectBuilder().add("x", 1)).build();
        JsonArray different = ChampollionJsonArray.of(List.of(ChampollionJsonObject.of(Map.of("op",
                Json.createValue("test"), "path", Json.createValue("/v"), "value", other))));
        var outcome = new AtomicReference<Object>();
        Thread small = new Thread(null, () -> {
            try {
                JsonObject same = new ChampollionJsonPatch(equal).apply(doc);
                ChampollionJsonPatch failing = new ChampollionJsonPatch(different);
                var e = assertThrows(JsonException.class, () -> failing.apply(doc));
                outcome.set(List.of(same, e.getMessage()));
            } catch (Throwable t) {
                outcome.set(t);
            }
        }, "small-stack", 256 * 1024);
        small.start();
        small.join();
        Object result = outcome.get();
        if (result instanceof Throwable t) throw new AssertionError(t);
        List<?> values = (List<?>) result;
        assertSame(doc, values.get(0));
        String message = (String) values.get(1);
        assertTrue(message.startsWith("Test op failed at /v: expected [{\"x\":1}], got [[[["), message);
        assertTrue(message.length() < 400, message);
    }

    /**
     * Random patches give what their operations give one by one through the public pointer, which copies what it
     * changes: the same result, the same failures, and the target left as it was.
     */
    @Test
    void aPatchAppliesAsItsOperationsOneByOne() {
        var random = new java.util.Random(20261211L);
        int applied = 0;
        for (int round = 0; round < 10_000; round++) {
            JsonStructure doc = (JsonStructure) randomContainer(random, 3);
            String before = doc.toString();
            var ops = new ArrayList<JsonValue>();
            JsonStructure expected = doc;
            boolean fails = false;
            for (int i = 0; i < 1 + random.nextInt(8) && !fails; i++) {
                JsonObject op = randomOp(random, expected);
                ops.add(op);
                try {
                    expected = oneByOne(expected, op);
                } catch (JsonException _) {
                    fails = true;
                }
            }
            var patch = new ChampollionJsonPatch(ChampollionJsonArray.of(ops));
            if (fails) {
                assertThrows(JsonException.class, () -> patch.apply(doc), ops::toString);
            } else {
                assertEquals(expected, patch.apply(doc), ops::toString);
                applied++;
            }
            assertEquals(before, doc.toString(), ops::toString);
        }
        assertTrue(applied > 2_000, applied + " patches applied");
    }

    private static JsonStructure oneByOne(JsonStructure doc, JsonObject op) {
        var path = new ChampollionJsonPointer(op.getString("path"));
        return switch (op.getString("op")) {
            case "add" -> path.add(doc, op.get("value"));
            case "replace" -> path.replace(doc, op.get("value"));
            case "remove" -> path.remove(doc);
            case "copy" -> path.add(doc, new ChampollionJsonPointer(op.getString("from")).getValue(doc));
            case "move" -> {
                var from = new ChampollionJsonPointer(op.getString("from"));
                JsonValue moved = from.getValue(doc);
                yield path.add(from.remove(doc), moved);
            }
            default -> {
                if (!ChampollionJsonPatch.equalsByValue(path.getValue(doc), op.get("value"))) {
                    throw new JsonException("test failed");
                }
                yield doc;
            }
        };
    }

    private static final String[] OPS = {"add", "add", "replace", "remove", "move", "copy", "test"};

    /** Mostly what takes values out of containers and puts them in deeper: what changes the levels of a draft. */
    private static final String[] NESTING_OPS = {"move", "move", "move", "remove", "remove", "add", "replace", "copy"};

    private static JsonObject randomOp(java.util.Random random, JsonStructure doc) {
        return randomOp(random, doc, OPS);
    }

    private static JsonObject randomOp(java.util.Random random, JsonStructure doc, String[] names) {
        String name = names[random.nextInt(names.length)];
        var op = Json.createObjectBuilder().add("op", name).add("path", randomPath(random, doc, !name.equals("test")));
        if (name.equals("move") || name.equals("copy")) op.add("from", randomPath(random, doc, false));
        if (name.equals("test")) {
            var at = new ChampollionJsonPointer(randomPath(random, doc, false));
            op.add("path", at.toString()).add("value", at.containsValue(doc) && random.nextBoolean()
                    ? at.getValue(doc) : randomValue(random, 1));
        } else if (!name.equals("remove") && !name.equals("move") && !name.equals("copy")) {
            op.add("value", randomValue(random, 2));
        }
        return op.build();
    }

    /** A pointer to a value of {@code doc}, or, now and then, one past it: a new member, {@code -}, or nowhere. */
    private static String randomPath(java.util.Random random, JsonValue doc, boolean mayAppend) {
        var path = new StringBuilder();
        JsonValue current = doc;
        while (true) {
            int size = current instanceof JsonObject o ? o.size() : current instanceof JsonArray a ? a.size() : -1;
            if (size < 0 || random.nextInt(3) == 0) return path.toString();
            if (mayAppend && random.nextInt(6) == 0) {
                return path.append(current instanceof JsonObject ? "/n" + random.nextInt(3) : "/-").toString();
            }
            if (size == 0) return path + "/" + (current instanceof JsonObject ? "z" : "0");
            if (current instanceof JsonObject o) {
                String key = new ArrayList<>(o.keySet()).get(random.nextInt(size));
                path.append('/').append(key);
                current = o.get(key);
            } else {
                int index = random.nextInt(size);
                path.append('/').append(index);
                current = ((JsonArray) current).get(index);
            }
        }
    }

    private static JsonValue randomContainer(java.util.Random random, int depth) {
        int size = random.nextInt(4);
        if (random.nextBoolean()) {
            var members = new LinkedHashMap<String, JsonValue>();
            for (int i = 0; i < size; i++) members.put("k" + random.nextInt(4), randomValue(random, depth - 1));
            return ChampollionJsonObject.of(members);
        }
        var items = new ArrayList<JsonValue>();
        for (int i = 0; i < size; i++) items.add(randomValue(random, depth - 1));
        return ChampollionJsonArray.of(items);
    }

    private static JsonValue randomValue(java.util.Random random, int depth) {
        if (depth > 0 && random.nextInt(3) > 0) return randomContainer(random, depth);
        return Json.createValue(random.nextInt(5));
    }

    @Test
    void equalsByValueComparesNumbersByValueAtAnyDepth() {
        assertTrue(ChampollionJsonPatch.equalsByValue(read("{\"a\":[1,{\"b\":2.0}],\"c\":null}"),
                read("{\"c\":null,\"a\":[1.0,{\"b\":2}]}")));
        assertFalse(ChampollionJsonPatch.equalsByValue(read("{\"a\":[1,{\"b\":2}]}"), read("{\"a\":[1,{\"b\":3}]}")));
        assertFalse(ChampollionJsonPatch.equalsByValue(read("{\"a\":[1,{\"b\":2}]}"), read("{\"a\":[1,{\"c\":2}]}")));
        assertFalse(ChampollionJsonPatch.equalsByValue(read("[[1],[2]]"), read("[[1],[2],[]]")));
        assertFalse(ChampollionJsonPatch.equalsByValue(read("[[1],[2]]"), read("[[1],{}]")));
        assertTrue(ChampollionJsonPatch.equalsByValue(read("[true,false,\"s\"]"), read("[true,false,\"s\"]")));
    }
}
