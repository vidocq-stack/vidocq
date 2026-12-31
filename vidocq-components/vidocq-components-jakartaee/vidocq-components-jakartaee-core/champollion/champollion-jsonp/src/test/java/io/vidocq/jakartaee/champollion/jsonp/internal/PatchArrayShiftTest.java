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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261219-35: an {@code add} or a {@code remove} at a low index of an array moved every item after it, in the
 * copy of the array the patch changes in place: a patch of {@code N} such operations cost {@code N} times the width of
 * the array. The copy now holds its items in chunks ({@link ChunkedItems}), and an operation moves those of one chunk.
 */
class PatchArrayShiftTest {

    private static JsonObject op(String name, String path, JsonValue value) {
        var op = Json.createObjectBuilder().add("op", name).add("path", path);
        return value == null ? op.build() : op.add("value", value).build();
    }

    private static JsonArray numbers(int size) {
        var values = new ArrayList<JsonValue>(size);
        for (int i = 0; i < size; i++) values.add(Json.createValue(i));
        return ChampollionJsonArray.of(values);
    }

    /** The work one apply of {@code ops} to {@code doc} does moving items inside the arrays it changes in place. */
    private static long stepsOf(JsonObject doc, JsonArrayBuilder ops) {
        var limits = new ChampollionJsonPatch.ApplyLimits(PatchLimits.DEFAULT_MAX_COPY_SIZE, 500);
        new ChampollionJsonPatch(ops.build()).apply(doc, limits);
        return limits.steps();
    }

    @Test
    void insertsAtTheFrontOfAWideArrayDoNotMoveItAll() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("x", numbers(100_000)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 5_000; i++) ops.add(op("add", "/x/0", Json.createValue(-i)));
        long steps = stepsOf(doc, ops);
        // 100,000 items moved by each of 5,000 inserts before: 500,000,000.
        assertTrue(steps <= 5_000L * ChunkedItems.MAX_CHUNK, steps + " steps");
    }

    @Test
    void removesAtTheFrontOfAWideArrayDoNotMoveItAll() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("x", numbers(100_000)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 5_000; i++) ops.add(op("remove", "/x/0", null));
        long steps = stepsOf(doc, ops);
        assertTrue(steps <= 5_000L * ChunkedItems.MAX_CHUNK, steps + " steps");
    }

    /** Inserts at both ends and in the middle, then removes in the same places: each costs a chunk, wherever it is. */
    @Test
    void insertsAndRemovesAnywhereInAWideArrayMoveAChunkAtMost() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("x", numbers(100_000)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 1_000; i++) {
            ops.add(op("add", "/x/0", Json.createValue(i)));
            ops.add(op("add", "/x/50000", Json.createValue(i)));
            ops.add(op("add", "/x/-", Json.createValue(i)));
            ops.add(op("remove", "/x/1", null));
            ops.add(op("remove", "/x/70000", null));
        }
        long steps = stepsOf(doc, ops);
        assertTrue(steps <= 5_000L * 2 * ChunkedItems.MAX_CHUNK, steps + " steps");
    }

    @Test
    void theResultOfFrontInsertsAndRemovesIsTheArrayOfTheirOperations() {
        JsonObject doc = ChampollionJsonObject.of(Map.of("x", numbers(3_000)));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < 2_000; i++) ops.add(op("add", "/x/0", Json.createValue(-1 - i)));
        for (int i = 0; i < 1_500; i++) ops.add(op("remove", "/x/0", null));
        JsonObject result = new ChampollionJsonPatch(ops.build()).apply(doc);
        // The 500 values -500 .. -1 come first, the last inserted first removed from the front, then 0 .. 2,999.
        var expected = new ArrayList<JsonValue>();
        for (int i = 500; i >= 1; i--) expected.add(Json.createValue(-i));
        for (int i = 0; i < 3_000; i++) expected.add(Json.createValue(i));
        assertEquals(expected, result.getJsonArray("x"));
        assertEquals(numbers(3_000), doc.getJsonArray("x"));
    }

    /**
     * Random patches over arrays wider than a chunk give what their operations give one by one through the public
     * pointer, which copies what it changes: the same result and the same failures.
     */
    @Test
    void aPatchOverWideArraysAppliesAsItsOperationsOneByOne() {
        var random = new Random(20261219L);
        int applied = 0;
        for (int round = 0; round < 12; round++) {
            JsonStructure doc = ChampollionJsonObject.of(Map.of("x", numbers(1_500 + random.nextInt(2_500)),
                    "y", ChampollionJsonArray.of(List.of(numbers(2_000), numbers(3)))));
            JsonStructure expected = doc;
            var ops = new ArrayList<JsonValue>();
            boolean fails = false;
            for (int i = 0; i < 1_500 && !fails; i++) {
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
                assertThrows(JsonException.class, () -> patch.apply(doc));
            } else {
                assertEquals(expected, patch.apply(doc));
                applied++;
            }
        }
        assertTrue(applied > 0, applied + " patches applied");
    }

    private static final String[] NAMES = {"add", "add", "add", "remove", "remove", "replace", "move", "copy", "test"};

    private static JsonObject randomOp(Random random, JsonStructure doc) {
        String name = NAMES[random.nextInt(NAMES.length)];
        String array = random.nextInt(3) == 0 ? "/y/0" : random.nextBoolean() ? "/x" : "/y/1";
        int size = ((JsonArray) new ChampollionJsonPointer(array).getValue(doc)).size();
        String path = array + "/" + (name.equals("add") && random.nextInt(8) == 0 ? "-"
                : String.valueOf(random.nextInt(size + (name.equals("add") ? 1 : 0))));
        var op = Json.createObjectBuilder().add("op", name).add("path", path);
        switch (name) {
            case "add", "replace" -> op.add("value", Json.createValue(random.nextInt(50)));
            case "move", "copy" -> {
                String other = random.nextBoolean() ? "/x" : "/y/0";
                int otherSize = ((JsonArray) new ChampollionJsonPointer(other).getValue(doc)).size();
                op.add("from", other + "/" + random.nextInt(otherSize));
            }
            case "test" -> op.add("value", new ChampollionJsonPointer(path).getValue(doc));
            default -> {
                // A remove has no value and no source.
            }
        }
        return op.build();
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
}
