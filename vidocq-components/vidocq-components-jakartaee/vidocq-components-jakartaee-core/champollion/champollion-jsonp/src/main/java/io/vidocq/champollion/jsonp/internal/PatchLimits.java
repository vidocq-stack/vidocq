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
     * Whether {@code value} holds more than {@code levels} objects and arrays one in the other, a container counting
     * one level: a scalar never does, an empty array does for a negative {@code levels}. The walk keeps its own stack
     * and goes no deeper than {@code levels + 1}.
     */
    static boolean nestsDeeperThan(JsonValue value, int levels) {
        Deque<Nested> pending = new ArrayDeque<>();
        pending.push(new Nested(value, 1));
        while (!pending.isEmpty()) {
            Nested current = pending.pop();
            Iterable<JsonValue> children = switch (current.value().getValueType()) {
                case OBJECT -> ((JsonObject) current.value()).values();
                case ARRAY -> (JsonArray) current.value();
                default -> null;
            };
            if (children == null) continue;
            if (current.level() > levels) return true;
            for (JsonValue child : children) pending.push(new Nested(child, current.level() + 1));
        }
        return false;
    }

    /** A value met by {@link #nestsDeeperThan}, at the level it would have if it is a container. */
    private record Nested(JsonValue value, int level) {}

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
