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

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;

/**
 * Bound on the work a JSON Patch of an untrusted client can force (BUG-20261206-107). A {@code copy} inserts its value
 * by reference: applying it costs nothing, but the document it leaves holds the value twice, and every later
 * traversal ({@code toString}, a writer, {@code equals}, {@code hashCode}) visits both. A patch of a kilobyte that
 * copies an array into itself thirty times names a document of billions of values.
 *
 * <p>The values the {@code copy} operations of one {@code apply} insert are summed, each weighed by the length of its
 * compact JSON text (strings and keys without their escapes), and the patch is refused with a {@code JsonException}
 * beyond {@link #DEFAULT_MAX_COPY_SIZE}. The other operations are not counted: {@code add}, {@code replace} and
 * {@code test} take their value from the patch, whose text already costs what it inserts, and {@code move} removes
 * what it inserts.</p>
 *
 * <p>The default is raised, or lowered, by the system property {@link #MAX_COPY_SIZE}, read at each {@code apply}. A
 * value that is no positive decimal integer is ignored and the default applies.</p>
 */
final class PatchLimits {

    /** The system property that bounds the size of the values the copies of one {@code apply} insert. */
    static final String MAX_COPY_SIZE = "io.vidocq.champollion.jsonp.maxPatchCopySize";

    /** Default of {@link #MAX_COPY_SIZE}: a million characters of JSON. */
    static final long DEFAULT_MAX_COPY_SIZE = 1_000_000L;

    private PatchLimits() {}

    /**
     * The largest sum of copied sizes one {@code apply} accepts. The property is read as a decimal number only, not
     * with {@code Long.getLong}, which reads {@code 010} as eight and {@code 0x10} as sixteen.
     */
    static long maxCopySize() {
        String text = System.getProperty(MAX_COPY_SIZE);
        if (text == null) return DEFAULT_MAX_COPY_SIZE;
        try {
            long value = Long.parseLong(text.strip());
            return value > 0 ? value : DEFAULT_MAX_COPY_SIZE;
        } catch (NumberFormatException _) {
            return DEFAULT_MAX_COPY_SIZE;
        }
    }

    /**
     * The levels of objects and arrays {@code value} holds one in the other, a container counting one and a scalar
     * none, or {@code cap} when there are more. The walk keeps its own stack and goes no deeper than {@code cap}. It
     * records, by identity, the levels of each container it completes in {@code known}, and does not walk a container
     * found there again: a value a patch moves back and forth is the same instance, and so are the values a container
     * rebuilt around them still holds, so one {@code apply} walks each of them once (BUG-20261210-63).
     */
    static int levels(JsonValue value, int cap, Map<JsonValue, Integer> known) {
        if (!isContainer(value)) return 0;
        Integer cached = known.get(value);
        if (cached != null) return cached;
        Deque<Walk> walks = new ArrayDeque<>();
        walks.push(new Walk(value));
        while (true) {
            Walk top = walks.getFirst();
            JsonValue child = top.nextUnknownContainer(known);
            if (child != null && walks.size() >= cap) {
                // The child would sit past the cap: so does the value.
                known.put(value, cap);
                return cap;
            }
            if (child != null) {
                walks.push(new Walk(child));
            } else {
                walks.pop();
                int levels = Math.min(cap, top.deepest + 1);
                known.put(top.value, levels);
                if (walks.isEmpty()) return levels;
                walks.getFirst().fold(levels);
            }
        }
    }

    private static boolean isContainer(JsonValue value) {
        JsonValue.ValueType type = value.getValueType();
        return type == JsonValue.ValueType.OBJECT || type == JsonValue.ValueType.ARRAY;
    }

    /** A container {@link #levels} is walking: its children not looked at yet, and the most levels of those seen. */
    private static final class Walk {
        private final JsonValue value;
        private final Iterator<JsonValue> children;
        private int deepest;

        Walk(JsonValue value) {
            this.value = value;
            this.children = value instanceof JsonObject object ? object.values().iterator()
                    : ((JsonArray) value).iterator();
        }

        /** The next child that is a container not known yet; the others are folded in on the way. */
        JsonValue nextUnknownContainer(Map<JsonValue, Integer> known) {
            while (children.hasNext()) {
                JsonValue child = children.next();
                Integer levels = isContainer(child) ? known.get(child) : Integer.valueOf(0);
                if (levels == null) return child;
                fold(levels);
            }
            return null;
        }

        void fold(int levels) {
            deepest = Math.max(deepest, levels);
        }
    }

    /**
     * The length of the compact JSON text of {@code value}, strings and keys counted without their escapes, or a number
     * above {@code limit} as soon as the count passes it: the walk stops there, so that it costs no more than the limit
     * however many times a value is shared. The walk keeps its own stack: a deep value does not overflow the thread's.
     */
    static long size(JsonValue value, long limit) {
        long size = 0;
        Deque<JsonValue> pending = new ArrayDeque<>();
        pending.push(value);
        while (!pending.isEmpty() && size <= limit) {
            JsonValue current = pending.pop();
            switch (current.getValueType()) {
                case OBJECT -> size = pushMembers((JsonObject) current, pending, size, limit);
                case ARRAY -> size = pushItems((JsonArray) current, pending, size, limit);
                case STRING -> size += ((JsonString) current).getString().length() + 2L;
                case NUMBER -> size += current.toString().length();
                case TRUE, NULL -> size += 4;
                case FALSE -> size += 5;
            }
        }
        return size;
    }

    /** Braces, commas, then each key, its quotes and its colon; the values are pushed while the size fits. */
    private static long pushMembers(JsonObject object, Deque<JsonValue> pending, long size, long limit) {
        long counted = size + 2 + Math.max(0, object.size() - 1);
        for (var member : object.entrySet()) {
            if (counted > limit) break;
            counted += member.getKey().length() + 3L;
            pending.push(member.getValue());
        }
        return counted;
    }

    /** Brackets and commas; the items are pushed only when they fit, so a long array is not walked past the limit. */
    private static long pushItems(JsonArray array, Deque<JsonValue> pending, long size, long limit) {
        long counted = size + 2 + Math.max(0, array.size() - 1);
        if (counted <= limit) {
            for (JsonValue item : array) pending.push(item);
        }
        return counted;
    }
}
