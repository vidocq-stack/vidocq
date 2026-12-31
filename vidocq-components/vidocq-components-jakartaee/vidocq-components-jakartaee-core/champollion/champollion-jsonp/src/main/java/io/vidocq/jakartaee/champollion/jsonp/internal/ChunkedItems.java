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

import jakarta.json.JsonValue;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * The items of an array that a JSON Patch changes in place (BUG-20261219-35): a list held in chunks of at most
 * {@link #MAX_CHUNK} items, in order. An insertion or a removal at a low index of an {@link ArrayList} moved every item
 * after it, so that {@code N} of them in an array of {@code W} items cost {@code N} times {@code W}: a patch of a few
 * hundred kilobytes held a CPU for tens of seconds. Here an insertion or a removal moves the items of one chunk, and
 * steps over the chunks before it: at most {@link #MAX_CHUNK} items and one step per {@link #MAX_CHUNK} / 2 items of
 * the array, whatever the index.
 *
 * <p>A chunk that grows past {@link #MAX_CHUNK} splits in two, and one that empties is dropped, so the number of chunks
 * stays within the width the array had and the insertions made, divided by half a chunk. The chunk last read or
 * changed is remembered with the index of its first item: a read next to the previous one, as a walk of the list makes,
 * finds its chunk at once; any other steps from there, forward or back, over the chunks in between.</p>
 *
 * <p>It is a {@link List} that behaves as an {@link ArrayList} does, for the one thread of the {@code apply} that
 * holds it. It is not a {@code JsonArray}: {@link ChampollionJsonArray#draftOf} wraps it.</p>
 */
final class ChunkedItems extends AbstractList<JsonValue> implements RandomAccess {

    /** The most items one chunk holds before it splits. */
    static final int MAX_CHUNK = 1_024;

    /**
     * The work done moving the items of the lists that share it: each reference moved by an insertion, a removal or a
     * split, and each chunk stepped over to find an index, for a test (BUG-20261219-35).
     */
    static final class Steps {
        private long count;

        void add(long steps) {
            count += steps;
        }

        long count() {
            return count;
        }
    }

    private final int maxChunk;
    private final Steps steps;
    private final List<ArrayList<JsonValue>> chunks = new ArrayList<>();
    private int size;
    /** The chunk last read or changed, and the index of its first item. */
    private int hint;
    private int hintStart;

    ChunkedItems(Collection<? extends JsonValue> source, Steps steps) {
        this(source, steps, MAX_CHUNK);
    }

    /** With chunks of {@code maxChunk} items at most, in place of {@link #MAX_CHUNK}: a test splits a small list. */
    ChunkedItems(Collection<? extends JsonValue> source, Steps steps, int maxChunk) {
        this.maxChunk = maxChunk;
        this.steps = steps;
        // Chunks half full: room for as many insertions as items they hold before the first split.
        int filled = Math.max(1, maxChunk / 2);
        ArrayList<JsonValue> chunk = null;
        for (JsonValue item : source) {
            if (chunk == null || chunk.size() >= filled) {
                chunk = new ArrayList<>(Math.min(maxChunk, 2 * filled));
                chunks.add(chunk);
            }
            chunk.add(item);
            size++;
        }
    }

    @Override public int size() {
        return size;
    }

    /** {@link List#equals}: the same items in the same order, whatever list holds them. */
    @Override public boolean equals(Object o) {
        return o == this || super.equals(o);
    }

    /** {@link List#hashCode}, from the chunks directly: no index to find. */
    @Override public int hashCode() {
        int hash = 1;
        for (ArrayList<JsonValue> chunk : chunks) {
            for (JsonValue item : chunk) hash = 31 * hash + item.hashCode();
        }
        return hash;
    }

    @Override public JsonValue get(int index) {
        Objects.checkIndex(index, size);
        int offset = locate(index);
        return chunks.get(hint).get(offset);
    }

    @Override public JsonValue set(int index, JsonValue item) {
        Objects.checkIndex(index, size);
        int offset = locate(index);
        return chunks.get(hint).set(offset, item);
    }

    @Override public void add(int index, JsonValue item) {
        Objects.checkIndex(index, size + 1);
        int offset;
        if (chunks.isEmpty()) {
            chunks.add(new ArrayList<>());
            hint = 0;
            hintStart = 0;
            offset = 0;
        } else if (index == size) {
            // The end: after the items of the last chunk, whichever chunk the hint holds.
            hint = chunks.size() - 1;
            offset = chunks.get(hint).size();
            hintStart = size - offset;
        } else {
            offset = locate(index);
        }
        ArrayList<JsonValue> chunk = chunks.get(hint);
        steps.add((long) chunk.size() - offset);
        chunk.add(offset, item);
        size++;
        modCount++;
        if (chunk.size() > maxChunk) split();
    }

    @Override public JsonValue remove(int index) {
        Objects.checkIndex(index, size);
        int offset = locate(index);
        ArrayList<JsonValue> chunk = chunks.get(hint);
        steps.add(chunk.size() - offset - 1L);
        JsonValue removed = chunk.remove(offset);
        size--;
        modCount++;
        if (chunk.isEmpty()) {
            steps.add((long) chunks.size() - hint);
            chunks.remove(hint);
            hint = 0;
            hintStart = 0;
        }
        return removed;
    }

    /** Cuts the chunk at {@link #hint}, grown past the limit, in two halves. */
    private void split() {
        ArrayList<JsonValue> chunk = chunks.get(hint);
        int half = chunk.size() / 2;
        List<JsonValue> tail = chunk.subList(half, chunk.size());
        var second = new ArrayList<JsonValue>(Math.min(maxChunk, 2 * (chunk.size() - half)));
        second.addAll(tail);
        tail.clear();
        steps.add(second.size() + ((long) chunks.size() - hint));
        chunks.add(hint + 1, second);
    }

    /**
     * Finds the chunk that holds {@code index}, a valid index, from the chunk last found: leaves it in {@link #hint}
     * with the index of its first item in {@link #hintStart}, and returns the offset of the item in it.
     */
    private int locate(int index) {
        int chunk = hint;
        int start = hintStart;
        while (index < start) {
            chunk--;
            start -= chunks.get(chunk).size();
            steps.add(1);
        }
        while (index >= start + chunks.get(chunk).size()) {
            start += chunks.get(chunk).size();
            chunk++;
            steps.add(1);
        }
        hint = chunk;
        hintStart = start;
        return index - start;
    }
}
