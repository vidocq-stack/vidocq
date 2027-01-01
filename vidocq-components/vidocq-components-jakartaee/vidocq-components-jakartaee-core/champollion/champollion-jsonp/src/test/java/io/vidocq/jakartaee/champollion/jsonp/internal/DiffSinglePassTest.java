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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code createDiff} and {@code createMergeDiff} compare each value once: a chain of nested objects over a large
 * array that differs in its last item used to compare the whole array again at every level.
 */
class DiffSinglePassTest {

    private static final int DEPTH = 300;
    private static final int ITEMS = 2_000;

    /** A string that counts the comparisons made with it. */
    private static final class Counted implements JsonString {
        static long comparisons;
        private final String text;

        Counted(String text) { this.text = text; }

        @Override public String getString() { return text; }
        @Override public CharSequence getChars() { return new StringBuilder(text); }
        @Override public ValueType getValueType() { return ValueType.STRING; }

        @Override public boolean equals(Object o) {
            comparisons++;
            return o instanceof JsonString s && text.equals(s.getString());
        }

        @Override public int hashCode() { return text.hashCode(); }
        @Override public String toString() { return '"' + text + '"'; }
    }

    /** The array of {@link #ITEMS} items, the last one {@code last}, under {@link #DEPTH} objects. */
    private static JsonObject chain(String last) {
        List<JsonValue> items = new ArrayList<>();
        for (int i = 0; i < ITEMS - 1; i++) items.add(new Counted("item" + i));
        items.add(new Counted(last));
        JsonValue value = ChampollionJsonArray.of(items);
        for (int level = 0; level < DEPTH; level++) value = ChampollionJsonObject.of(Map.of("k", value));
        return (JsonObject) value;
    }

    @Test
    void aPatchDiffComparesEachValueOnce() {
        JsonObject source = chain("before");
        JsonObject target = chain("after");
        Counted.comparisons = 0;
        var patch = ChampollionJsonPatchDiff.diff((JsonStructure) source, (JsonStructure) target);
        assertEquals(1, patch.toJsonArray().size());
        assertTrue(Counted.comparisons <= 2L * ITEMS, Counted.comparisons + " comparisons");
    }

    @Test
    void aMergeDiffComparesEachValueOnce() {
        JsonObject source = chain("before");
        JsonObject target = chain("after");
        Counted.comparisons = 0;
        var patch = ChampollionJsonMergePatch.diff(source, target);
        assertEquals(DEPTH, depth(patch.toJsonValue()));
        assertTrue(Counted.comparisons <= 2L * ITEMS, Counted.comparisons + " comparisons");
    }

    private static int depth(JsonValue value) {
        int depth = 0;
        while (value instanceof JsonObject object && object.containsKey("k")) {
            value = object.get("k");
            depth++;
        }
        return depth;
    }

    @Test
    void theDiffOfEqualValuesIsEmpty() {
        JsonObject same = chain("same");
        assertEquals(0, ChampollionJsonPatchDiff.diff((JsonStructure) same, (JsonStructure) chain("same")).toJsonArray().size());
        assertEquals(Json.createObjectBuilder().build(), ChampollionJsonMergePatch.diff(same, chain("same")).toJsonValue());
        assertEquals(Json.createValue(5), ChampollionJsonMergePatch.diff(Json.createValue(5), Json.createValue(5)).toJsonValue());
    }
}
