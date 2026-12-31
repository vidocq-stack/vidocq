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
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The containers one JSON Patch {@code apply} changes in place (BUG-20261210-65). An {@code add}, a {@code replace} or
 * a {@code remove} copied the container it changed and each one above it, so a patch cost its operations times the
 * width of those containers: 50,000 adds to an array of 100,000 values took about 200 s. Now the first operation that
 * changes a container copies it into a draft ({@link ChampollionJsonObject#draftOf}, {@link ChampollionJsonArray#draftOf}),
 * which the operations after it change in place; when {@code apply} returns, each draft is copied into an immutable
 * container ({@link #freeze}). Each container a patch changes is so copied twice at most, whatever the number of
 * operations.
 *
 * <p>A draft is held in one place of the document only: the target, and the values of the patch, are never drafts;
 * a {@code move} carries a draft whole to its new place; a {@code copy} inserts a frozen copy of what it copies. So
 * changing a draft in place changes the document at that one place, and the containers on the way down to it are the
 * drafts the pointer walked. A draft never leaves {@code apply}: a draft is told by its mutable members, which no other
 * container has, without a set that would keep the drafts the document dropped.</p>
 */
final class PatchDrafts {

    /** The references copied into drafts and out of them, for a test. */
    private long copied;

    /** The work done moving the items of the array drafts, for a test (BUG-20261219-35). */
    private final ChunkedItems.Steps steps = new ChunkedItems.Steps();

    /** The references copied so far into drafts, and from drafts into immutable containers. */
    long copied() {
        return copied;
    }

    /** The references moved and the chunks stepped over by insertions and removals in the array drafts so far. */
    long steps() {
        return steps.count();
    }

    static boolean isDraft(JsonValue value) {
        return value instanceof ChampollionJsonObject object ? object.isDraft()
                : value instanceof ChampollionJsonArray array && array.isDraft();
    }

    /** {@code value} when it is a draft or no container; else a draft copy of it, which the caller puts in its place. */
    JsonValue own(JsonValue value) {
        if (isDraft(value)) return value;
        if (value instanceof JsonObject object) {
            copied += object.size();
            return ChampollionJsonObject.draftOf(object);
        }
        if (value instanceof JsonArray array) {
            copied += array.size();
            return ChampollionJsonArray.draftOf(array, steps);
        }
        return value;
    }

    /**
     * {@code value} with each draft it holds, itself included, copied into an immutable container; the drafts are left
     * as they are, so a draft may still change where it is without reaching the copy. Only drafts are walked: a
     * container that is no draft holds none. The walk keeps its own stack.
     */
    JsonValue freeze(JsonValue value) {
        if (!isDraft(value)) return value;
        IdentityHashMap<JsonValue, JsonValue> frozen = new IdentityHashMap<>();
        Deque<JsonValue> pending = new ArrayDeque<>();
        pending.push(value);
        while (!pending.isEmpty()) {
            JsonValue draft = pending.getFirst();
            if (frozen.containsKey(draft)) {
                pending.pop();
                continue;
            }
            // Its drafts not frozen yet go above it; it is copied once they all are, when it is on top again.
            boolean ready = true;
            for (JsonValue child : children(draft)) {
                if (isDraft(child) && !frozen.containsKey(child)) {
                    pending.push(child);
                    ready = false;
                }
            }
            if (ready) {
                pending.pop();
                frozen.put(draft, immutableCopy(draft, frozen));
            }
        }
        return frozen.get(value);
    }

    private static Collection<JsonValue> children(JsonValue draft) {
        return draft instanceof ChampollionJsonObject object ? object.draftMembers().values()
                : ((ChampollionJsonArray) draft).draftItems();
    }

    /** The immutable copy of {@code draft}, whose drafts are all in {@code frozen}. */
    private JsonValue immutableCopy(JsonValue draft, IdentityHashMap<JsonValue, JsonValue> frozen) {
        if (draft instanceof ChampollionJsonObject object) {
            Map<String, JsonValue> members = object.draftMembers();
            copied += members.size();
            var copy = LinkedHashMap.<String, JsonValue>newLinkedHashMap(members.size());
            members.forEach((key, child) -> copy.put(key, frozen.getOrDefault(child, child)));
            return ChampollionJsonObject.of(copy);
        }
        List<JsonValue> items = ((ChampollionJsonArray) draft).draftItems();
        copied += items.size();
        var copy = new ArrayList<JsonValue>(items.size());
        for (JsonValue child : items) copy.add(frozen.getOrDefault(child, child));
        return ChampollionJsonArray.of(copy);
    }
}
