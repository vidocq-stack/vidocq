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
import jakarta.json.JsonObject;
import jakarta.json.JsonPatch;
import jakarta.json.JsonString;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261219-36: the diff of two documents copied the whole pointer of a value into the pointer of each child, and
 * kept one copy per operation it emitted, so that a long key over a wide array cost the length of the key times the
 * width of the array, in time and in memory. A pointer is now a link to the pointer of its parent and one more token,
 * shared by all its children, and its text is written when something reads it.
 */
class PatchDiffCostTest {

    private static JsonStructure read(String text) {
        try (var reader = Json.createReader(new java.io.StringReader(text))) {
            return reader.read();
        }
    }

    private static String repeat(char c, int count) {
        return String.valueOf(c).repeat(count);
    }

    private static JsonObject under(String key, JsonValue value) {
        return ChampollionJsonObject.of(Map.of(key, value));
    }

    private static JsonArray filled(int size, int value) {
        var items = new ArrayList<JsonValue>(size);
        for (int i = 0; i < size; i++) items.add(Json.createValue(value));
        return ChampollionJsonArray.of(items);
    }

    /** A key a hundred thousand characters long, over an array of 5,000 values that all differ: the key is copied once. */
    @Test
    void aLongKeyIsNotCopiedIntoThePointerOfEachChild() {
        String key = repeat('k', 100_000);
        var copied = new PointerPath.Copied();
        JsonPatch patch = ChampollionJsonPatchDiff.diff(under(key, filled(5_000, 0)), under(key, filled(5_000, 1)), copied);
        assertEquals(5_000, patch.toJsonArray().size());
        // The key, and the five thousand indexes of at most four digits; the key copied 5,000 times before.
        assertTrue(copied.chars() <= 100_000 + 5_000 * 4, copied.chars() + " characters copied");
    }

    @Test
    void equalValuesUnderALongKeyCostNothingMoreThanTheKey() {
        String key = repeat('k', 100_000);
        var copied = new PointerPath.Copied();
        JsonObject same = under(key, filled(20_000, 0));
        JsonPatch patch = ChampollionJsonPatchDiff.diff(same, under(key, filled(20_000, 0)), copied);
        assertEquals(0, patch.toJsonArray().size());
        assertEquals(0, copied.chars(), "equal documents: no pointer is built");
        // One member differs among many equal: its pointer is the only one written, and only when read.
        JsonArrayBuilder changed = Json.createArrayBuilder();
        for (int i = 0; i < 20_000; i++) changed.add(i == 19_999 ? 1 : 0);
        var copiedOne = new PointerPath.Copied();
        JsonPatch one = ChampollionJsonPatchDiff.diff(same, under(key, changed.build()), copiedOne);
        assertEquals(1, one.toJsonArray().size());
        assertTrue(copiedOne.chars() <= 100_000 + 20_000 * 5, copiedOne.chars() + " characters copied");
    }

    /** The text of a pointer is written when it is read, once per reading, and the operations keep no copy of it. */
    @Test
    void thePathOfAnOperationIsWrittenWhenItIsRead() {
        String key = repeat('k', 10_000);
        var copied = new PointerPath.Copied();
        JsonPatch patch = ChampollionJsonPatchDiff.diff(under(key, filled(100, 0)), under(key, filled(100, 1)), copied);
        long built = copied.chars();
        JsonArray ops = patch.toJsonArray();
        assertEquals(built, copied.chars(), "the patch holds the operations, not their text");
        String path = ops.getJsonObject(7).getString("path");
        assertEquals("/" + key + "/7", path);
        assertEquals(built + path.length(), copied.chars());
    }

    /** What the diff emits, as before: the operations, their order and the text of their paths. */
    @Test
    void theOperationsAreThoseOfRfc6902() {
        JsonStructure source = read("{\"a/b\":{\"m~n\":[1,2,3,{\"x\":1}],\"\":0},\"gone\":true,\"same\":[1]}");
        JsonStructure target = read("{\"a/b\":{\"m~n\":[1,5,{\"x\":2}],\"\":0,\"new\":null},\"same\":[1],\"added\":[]}");
        JsonArray expected = (JsonArray) read("[" + String.join(",",
                "{\"op\":\"replace\",\"path\":\"/a~1b/m~0n/1\",\"value\":5}",
                "{\"op\":\"replace\",\"path\":\"/a~1b/m~0n/2\",\"value\":{\"x\":2}}",
                "{\"op\":\"remove\",\"path\":\"/a~1b/m~0n/3\"}",
                "{\"op\":\"add\",\"path\":\"/a~1b/new\",\"value\":null}",
                "{\"op\":\"remove\",\"path\":\"/gone\"}",
                "{\"op\":\"add\",\"path\":\"/added\",\"value\":[]}") + "]");
        JsonPatch patch = ChampollionJsonPatchDiff.diff(source, target);
        assertEquals(expected, patch.toJsonArray());
        assertEquals(expected.toString(), patch.toJsonArray().toString());
        assertEquals(target, patch.apply(source));
        // The replacement of the whole document: the empty pointer.
        JsonPatch whole = ChampollionJsonPatchDiff.diff(source, (JsonStructure) read("[1]"));
        assertEquals(read("[{\"op\":\"replace\",\"path\":\"\",\"value\":[1]}]"), whole.toJsonArray());
    }

    /** The diff of random documents is what the eager algorithm, which concatenated the pointers, gives. */
    @Test
    void theDiffOfRandomDocumentsIsTheEagerOnes() {
        var random = new Random(20261219L);
        int emitted = 0;
        for (int round = 0; round < 5_000; round++) {
            JsonStructure source = (JsonStructure) randomContainer(random, 4);
            JsonStructure target = random.nextInt(4) == 0 ? source : (JsonStructure) randomContainer(random, 4);
            JsonArray expected = eagerDiff(source, target);
            JsonPatch patch = ChampollionJsonPatchDiff.diff(source, target);
            assertEquals(expected, patch.toJsonArray(), () -> source + " -> " + target);
            assertEquals(patch.toJsonArray(), expected, () -> source + " -> " + target);
            assertEquals(expected.toString(), patch.toJsonArray().toString());
            assertEquals(expected.hashCode(), patch.toJsonArray().hashCode());
            assertEquals(target, patch.apply(source), () -> source + " -> " + target);
            emitted += expected.size();
        }
        assertTrue(emitted > 5_000, emitted + " operations compared");
    }

    /** The paths are strings for every reader of a patch: equal to strings of the same text, whoever made them. */
    @Test
    void aPathIsAStringLikeAnyOther() {
        var root = PointerPath.root(new PointerPath.Copied());
        JsonString path = root.child("a~1b").child("0");
        assertEquals(JsonValue.ValueType.STRING, path.getValueType());
        assertEquals("/a~1b/0", path.getString());
        assertEquals("/a~1b/0", path.getChars().toString());
        assertEquals("\"/a~1b/0\"", path.toString());
        JsonString same = Json.createValue("/a~1b/0");
        assertEquals(same, path);
        // The other way round: the pointer is the one that compares.
        assertEquals(List.of(path), List.of(same));
        assertEquals(same.hashCode(), path.hashCode());
        assertNotEquals(Json.createValue("/a~1b/1"), path);
        assertNotEquals(List.of(path), List.of(Json.createValue("/a~1b/1")));
        assertNotEquals(JsonValue.NULL, path);
        assertEquals("", root.getString());
        assertEquals(Json.createValue(""), root);
        assertEquals("\"\"", root.toString());
        // A sibling does not see what its brother adds.
        assertEquals("/a~1b/1", root.child("a~1b").child("1").getString());
    }

    // ---- the algorithm before the change, to compare with ----

    private static JsonArray eagerDiff(JsonStructure source, JsonStructure target) {
        var ops = new ArrayList<JsonValue>();
        eager("", source, target, ops);
        return ChampollionJsonArray.of(ops);
    }

    private static void eager(String pointer, JsonValue source, JsonValue target, List<JsonValue> ops) {
        if (ChampollionJsonPatch.equalsByValue(source, target)) return;
        if (source instanceof JsonObject so && target instanceof JsonObject to) {
            var keys = new LinkedHashSet<String>(so.keySet());
            keys.addAll(to.keySet());
            for (String k : keys) {
                String child = pointer + "/" + k.replace("~", "~0").replace("/", "~1");
                if (so.containsKey(k) && !to.containsKey(k)) {
                    ops.add(op("remove", child, null));
                } else if (!so.containsKey(k)) {
                    ops.add(op("add", child, to.get(k)));
                } else {
                    eager(child, so.get(k), to.get(k), ops);
                }
            }
        } else if (source instanceof JsonArray sa && target instanceof JsonArray ta) {
            int common = Math.min(sa.size(), ta.size());
            for (int i = 0; i < common; i++) eager(pointer + "/" + i, sa.get(i), ta.get(i), ops);
            for (int i = sa.size() - 1; i >= ta.size(); i--) ops.add(op("remove", pointer + "/" + i, null));
            for (int i = sa.size(); i < ta.size(); i++) ops.add(op("add", pointer + "/" + i, ta.get(i)));
        } else {
            ops.add(op("replace", pointer, target));
        }
    }

    private static JsonObject op(String name, String path, JsonValue value) {
        var op = Json.createObjectBuilder().add("op", name).add("path", path);
        return value == null ? op.build() : op.add("value", value).build();
    }

    private static final String[] KEYS = {"a", "b", "a/b", "m~n", "", "~1", "é", "k k"};

    private static JsonValue randomContainer(Random random, int depth) {
        int size = random.nextInt(5);
        if (random.nextBoolean()) {
            var members = new LinkedHashMap<String, JsonValue>();
            for (int i = 0; i < size; i++) members.put(KEYS[random.nextInt(KEYS.length)], randomValue(random, depth - 1));
            return ChampollionJsonObject.of(members);
        }
        var items = new ArrayList<JsonValue>();
        for (int i = 0; i < size; i++) items.add(randomValue(random, depth - 1));
        return ChampollionJsonArray.of(items);
    }

    private static JsonValue randomValue(Random random, int depth) {
        if (depth > 0 && random.nextInt(3) > 0) return randomContainer(random, depth);
        return random.nextInt(4) == 0 ? JsonValue.NULL : Json.createValue(random.nextInt(3));
    }
}
