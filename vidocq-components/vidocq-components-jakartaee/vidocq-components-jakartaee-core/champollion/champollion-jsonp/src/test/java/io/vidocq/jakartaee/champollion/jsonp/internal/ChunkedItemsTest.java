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
import jakarta.json.JsonValue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261219-35: the items of an array a JSON Patch changes in place are a {@link ChunkedItems}, which holds them in
 * chunks so that an insertion or a removal moves the items of one chunk, not all those after it. It is a {@link List}
 * that behaves as an {@link ArrayList} does.
 */
class ChunkedItemsTest {

    private static JsonValue value(int i) {
        return Json.createValue(i);
    }

    private static List<JsonValue> values(int count) {
        var values = new ArrayList<JsonValue>(count);
        for (int i = 0; i < count; i++) values.add(value(i));
        return values;
    }

    @Test
    void itHoldsTheItemsItWasMadeFromInOrder() {
        for (int count : new int[] {0, 1, 2, 3, 7, 8, 9, 100, 1_025}) {
            var items = new ChunkedItems(values(count), new ChunkedItems.Steps(), 8);
            assertEquals(values(count), items, "count " + count);
            assertEquals(count, items.size());
            assertEquals(count == 0, items.isEmpty());
        }
    }

    /** The same random insertions, removals, replacements and reads as an {@link ArrayList}, at several chunk sizes. */
    @Test
    void itBehavesAsAnArrayListDoes() {
        var random = new Random(20261219L);
        for (int maxChunk : new int[] {2, 3, 4, 8, 64, ChunkedItems.MAX_CHUNK}) {
            List<JsonValue> expected = new ArrayList<>(values(random.nextInt(200)));
            var items = new ChunkedItems(expected, new ChunkedItems.Steps(), maxChunk);
            int next = 1_000;
            for (int step = 0; step < 6_000; step++) {
                switch (random.nextInt(8)) {
                    case 0, 1, 2 -> {
                        int index = random.nextInt(expected.size() + 1);
                        JsonValue added = value(next++);
                        expected.add(index, added);
                        items.add(index, added);
                    }
                    case 3 -> {
                        JsonValue added = value(next++);
                        assertTrue(items.add(added));
                        expected.add(added);
                    }
                    case 4, 5 -> {
                        if (expected.isEmpty()) break;
                        int index = random.nextInt(expected.size());
                        assertSame(expected.remove(index), items.remove(index));
                    }
                    case 6 -> {
                        if (expected.isEmpty()) break;
                        int index = random.nextInt(expected.size());
                        JsonValue set = value(next++);
                        assertSame(expected.set(index, set), items.set(index, set));
                    }
                    default -> {
                        if (expected.isEmpty()) break;
                        int index = random.nextInt(expected.size());
                        assertSame(expected.get(index), items.get(index));
                    }
                }
                assertEquals(expected.size(), items.size());
            }
            assertEquals(expected, items, "chunks of " + maxChunk);
            assertEquals(expected.hashCode(), items.hashCode());
            assertEquals(expected, new ArrayList<>(items));
            var read = new ArrayList<JsonValue>();
            for (JsonValue item : items) read.add(item);
            assertEquals(expected, read);
            // Read at random, back and forth, from wherever the last read or change left it.
            for (int i = 0; i < 2_000 && !expected.isEmpty(); i++) {
                int index = random.nextInt(expected.size());
                assertSame(expected.get(index), items.get(index));
            }
        }
    }

    @Test
    void anIndexOutOfBoundsIsRefusedAsAnArrayListRefusesIt() {
        var items = new ChunkedItems(values(5), new ChunkedItems.Steps(), 4);
        var empty = new ChunkedItems(List.of(), new ChunkedItems.Steps(), 4);
        JsonValue zero = value(0);
        assertThrows(IndexOutOfBoundsException.class, () -> items.get(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> items.get(5));
        assertThrows(IndexOutOfBoundsException.class, () -> items.set(5, zero));
        assertThrows(IndexOutOfBoundsException.class, () -> items.remove(5));
        assertThrows(IndexOutOfBoundsException.class, () -> items.remove(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> items.add(6, zero));
        assertThrows(IndexOutOfBoundsException.class, () -> items.add(-1, zero));
        assertEquals(values(5), items);
        assertThrows(IndexOutOfBoundsException.class, () -> empty.get(0));
    }

    @Test
    void anIteratorFailsWhenTheItemsChangeUnderIt() {
        var items = new ChunkedItems(values(10), new ChunkedItems.Steps(), 4);
        Iterator<JsonValue> iterator = items.iterator();
        iterator.next();
        items.add(0, value(99));
        assertThrows(ConcurrentModificationException.class, iterator::next);
        // A replacement is no structural change.
        Iterator<JsonValue> other = items.iterator();
        other.next();
        items.set(3, value(98));
        assertTrue(other.hasNext());
        other.next();
    }

    /**
     * The work of an insertion or a removal is the items of one chunk and the chunks it steps over, however wide the
     * list: the front of a list of 100,000 items costs what the front of one of a hundred does, at most one chunk.
     */
    @Test
    void anInsertionAtTheFrontMovesOneChunkAtMost() {
        var steps = new ChunkedItems.Steps();
        var items = new ChunkedItems(values(100_000), steps, ChunkedItems.MAX_CHUNK);
        for (int i = 0; i < 2_000; i++) items.add(0, value(-i));
        for (int i = 0; i < 2_000; i++) items.remove(0);
        for (int i = 0; i < 2_000; i++) items.add(items.size() / 2, value(-i));
        assertEquals(102_000, items.size());
        // 6,000 operations at a chunk of 1,024 items or less and some chunks stepped over; 100,000 and more each before.
        assertTrue(steps.count() <= 6_000L * 2 * ChunkedItems.MAX_CHUNK, steps.count() + " steps");
        assertNotEquals(0, steps.count());
    }
}
