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

import jakarta.json.JsonArray;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.util.AbstractList;
import java.util.List;

/**
 * Immutable {@link JsonArray} implementation. Delegates to an unmodifiable
 * {@code List<JsonValue>}. Jakarta JSON-P §4.2.
 */
public final class ChampollionJsonArray extends AbstractList<JsonValue> implements JsonArray {

    private final List<JsonValue> values;

    private ChampollionJsonArray(List<JsonValue> values) {
        this.values = values;
    }

    public static ChampollionJsonArray of(List<? extends JsonValue> values) {
        if (values == null) throw new IllegalArgumentException("values is null");
        return new ChampollionJsonArray(List.copyOf(values));
    }

    /**
     * A copy of {@code source} that a JSON Patch changes in place during one {@code apply}, through
     * {@link #draftItems()} (BUG-20261210-65). A draft never leaves the {@code apply} that made it: the patch hands
     * back an array made with {@link #of} instead. Its items are held in chunks, so that an insertion or a removal
     * at a low index moves a chunk, not the whole array (BUG-20261219-35); {@code steps} counts the work.
     */
    static ChampollionJsonArray draftOf(List<? extends JsonValue> source, ChunkedItems.Steps steps) {
        return new ChampollionJsonArray(new ChunkedItems(source, steps));
    }

    /** Whether this array is a draft of {@link #draftOf}: its items are a list only the patch holds. */
    boolean isDraft() {
        return values instanceof ChunkedItems;
    }

    /** The items of a draft, which its patch changes in place; those of any other array refuse a change. */
    List<JsonValue> draftItems() {
        return values;
    }

    @Override public ValueType getValueType() { return ValueType.ARRAY; }

    @Override public JsonValue get(int index) { return values.get(index); }
    @Override public int size() { return values.size(); }

    // ===== JsonArray helpers =====

    @Override public JsonObject getJsonObject(int index) { return (JsonObject) values.get(index); }
    @Override public JsonArray getJsonArray(int index) { return (JsonArray) values.get(index); }
    @Override public JsonNumber getJsonNumber(int index) { return (JsonNumber) values.get(index); }
    @Override public JsonString getJsonString(int index) { return (JsonString) values.get(index); }

    @Override public String getString(int index) { return getJsonString(index).getString(); }

    @Override public String getString(int index, String defaultValue) {
        try { return getString(index); } catch (Exception _) { return defaultValue; }
    }

    @Override public int getInt(int index) { return getJsonNumber(index).intValue(); }

    @Override public int getInt(int index, int defaultValue) {
        try { return getInt(index); } catch (Exception _) { return defaultValue; }
    }

    @Override public boolean getBoolean(int index) {
        // By value type: a TRUE or FALSE of another implementation is a boolean too (BUG-20261127-90).
        return switch (values.get(index).getValueType()) {
            case TRUE -> true;
            case FALSE -> false;
            default -> throw new ClassCastException("Element at index " + index + " is not a boolean");
        };
    }

    @Override public boolean getBoolean(int index, boolean defaultValue) {
        try { return getBoolean(index); } catch (Exception _) { return defaultValue; }
    }

    @Override public boolean isNull(int index) {
        return values.get(index).getValueType() == JsonValue.ValueType.NULL;
    }

    @Override
    public <T extends JsonValue> List<T> getValuesAs(Class<T> clazz) {
        @SuppressWarnings("unchecked")
        List<T> typed = (List<T>) values;
        return typed;
    }

    /**
     * {@link List#equals} contract (JSON-P §4.2: a {@code JsonArray} equals any list holding equal
     * values in the same order); compares the backing lists directly when both sides are ours.
     */
    @Override public boolean equals(Object o) {
        if (o instanceof ChampollionJsonArray other) return values.equals(other.values);
        return super.equals(o);
    }

    /** {@link List#hashCode} contract, computed by the backing list. */
    @Override public int hashCode() { return values.hashCode(); }

    @Override public String toString() {
        return appendTo(new StringBuilder()).toString();
    }

    /** Writes the text of this array, and of what it holds, into {@code sb}: the whole value goes into one buffer. */
    StringBuilder appendTo(StringBuilder sb) {
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            ChampollionJsonObject.appendValue(sb, values.get(i));
        }
        return sb.append(']');
    }
}
