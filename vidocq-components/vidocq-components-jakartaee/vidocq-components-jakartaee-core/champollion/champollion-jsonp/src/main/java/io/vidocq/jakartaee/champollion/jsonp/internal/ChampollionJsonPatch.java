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
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonPatch;
import jakarta.json.JsonString;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

/**
 * Immutable {@link JsonPatch} implementation conforming to RFC 6902.
 *
 * <p>Application semantics: each operation is applied to the current state
 * (the result of previous operations). Any error (missing path for replace,
 * failing test, etc.) aborts application with a {@link JsonException}.</p>
 */
public final class ChampollionJsonPatch implements JsonPatch {

    /** RFC 6902 operation member carrying the value of add, replace and test. */
    private static final String VALUE_MEMBER = "value";

    /** The longest text of a value, a path or an operation name an exception message holds. */
    private static final int MESSAGE_TEXT_LENGTH = 100;

    /** The level of the value of an add or a replace in the patch: {@code /<operation>/value}. */
    private static final int PATCH_VALUE_LEVEL = 2;

    private final JsonArray operations;

    public ChampollionJsonPatch(JsonArray operations) {
        Objects.requireNonNull(operations, "operations is null");
        this.operations = operations;
    }

    @Override public <T extends JsonStructure> T apply(T target) {
        return apply(target, new ApplyLimits(PatchLimits.maxCopySize(), NestingLimits.maxNestingDepth()));
    }

    /** {@link #apply(JsonStructure)} within {@code limits}, which a test may look into afterwards. */
    <T extends JsonStructure> T apply(T target, ApplyLimits limits) {
        JsonStructure current = target;
        for (JsonValue op : operations) {
            if (!(op instanceof JsonObject opObj)) {
                throw new JsonException("Patch operation must be an object");
            }
            current = applyOne(current, opObj, limits);
            limits.sweep(current);
        }
        // The containers the operations changed in place are copied into immutable ones (BUG-20261210-65).
        @SuppressWarnings("unchecked")
        T result = (T) limits.drafts.freeze(current);
        return result;
    }

    @Override public JsonArray toJsonArray() { return operations; }

    /** Applies the operation {@code op} to {@code target}, changing its drafts in place; package-private for a test. */
    JsonStructure applyOne(JsonStructure target, JsonObject op, ApplyLimits limits) {
        String name = requireString(op, "op");
        return switch (name) {
            case "add" -> applyAdd(target, op, limits);
            case "remove" -> applyRemove(target, op, limits);
            case "replace" -> applyReplace(target, op, limits);
            case "move" -> applyMove(target, op, limits);
            case "copy" -> applyCopy(target, op, limits);
            case "test" -> applyTest(target, op);
            default -> throw new JsonException("Unknown patch op: " + abbreviate(name));
        };
    }

    private JsonStructure applyAdd(JsonStructure target, JsonObject op, ApplyLimits limits) {
        var pointer = pointerOf(op, "path");
        JsonValue value = requireMember(op, VALUE_MEMBER);
        limits.checkNesting(pointer, PATCH_VALUE_LEVEL, value);
        return pointer.addInPlace(target, value, limits.drafts, limits::changed);
    }

    private JsonStructure applyRemove(JsonStructure target, JsonObject op, ApplyLimits limits) {
        var pointer = pointerOf(op, "path");
        return pointer.removeInPlace(target, limits.drafts, limits::changed);
    }

    private JsonStructure applyReplace(JsonStructure target, JsonObject op, ApplyLimits limits) {
        var pointer = pointerOf(op, "path");
        JsonValue value = requireMember(op, VALUE_MEMBER);
        limits.checkNesting(pointer, PATCH_VALUE_LEVEL, value);
        return pointer.replaceInPlace(target, value, limits.drafts, limits::changed);
    }

    private JsonStructure applyMove(JsonStructure target, JsonObject op, ApplyLimits limits) {
        var from = pointerOf(op, "from");
        var path = pointerOf(op, "path");
        JsonValue moved = from.getValue(target);
        limits.checkNesting(path, from.tokenCount(), moved);
        JsonStructure removed = from.removeInPlace(target, limits.drafts, limits::changed);
        return path.addInPlace(removed, moved, limits.drafts, limits::changed);
    }

    /**
     * The copy inserts an immutable copy of the drafts the copied value holds: shared, a draft changed later at one
     * place would change at the other. The copy is charged before: its cost is bounded by the copy limit.
     */
    private JsonStructure applyCopy(JsonStructure target, JsonObject op, ApplyLimits limits) {
        var from = pointerOf(op, "from");
        var path = pointerOf(op, "path");
        JsonValue source = from.getValue(target);
        limits.charge(source);
        JsonValue copied = limits.drafts.freeze(source);
        limits.checkNesting(path, from.tokenCount(), copied);
        return path.addInPlace(target, copied, limits.drafts, limits::changed);
    }

    private JsonStructure applyTest(JsonStructure target, JsonObject op) {
        var path = pointerOf(op, "path");
        JsonValue expected = requireMember(op, VALUE_MEMBER);
        JsonValue actual = path.getValue(target);
        if (!equalsByValue(actual, expected)) {
            throw new JsonException("Test op failed at " + abbreviate(path.toString()) + ": expected "
                    + abbreviate(expected) + ", got " + abbreviate(actual));
        }
        return target;
    }

    /**
     * The limits of one {@code apply}: the sizes of the values its copies insert, summed against
     * {@link PatchLimits#MAX_COPY_SIZE} (BUG-20261206-107), and the nesting of the document it builds, against
     * {@link NestingLimits#MAX_NESTING_DEPTH} (BUG-20261210-63).
     */
    static final class ApplyLimits {
        private final long maxCopy;
        private final int maxDepth;
        /**
         * The levels of the containers this {@code apply} has walked, by identity (capped at {@code maxDepth}). A
         * container an operation changes keeps its levels when the change tells them, else is forgotten; a container a
         * draft replaces is forgotten, and a sweep forgets those the document no longer holds: kept, every version of
         * a wide object rebuilt or dropped at each operation stayed in memory until {@code apply} returned, gigabytes
         * for a patch of a few hundred kilobytes.
         */
        private final PatchLimits.KnownLevels levels;
        /** The containers this {@code apply} changes in place (BUG-20261210-65). */
        final PatchDrafts drafts = new PatchDrafts();
        private long used;

        ApplyLimits(long maxCopy, int maxDepth) {
            this(maxCopy, maxDepth, PatchLimits.KnownLevels.SWEEP_FLOOR);
        }

        /** With {@code sweepFloor} in place of {@link PatchLimits.KnownLevels#SWEEP_FLOOR}. */
        ApplyLimits(long maxCopy, int maxDepth, long sweepFloor) {
            this.maxCopy = maxCopy;
            this.maxDepth = maxDepth;
            this.levels = new PatchLimits.KnownLevels(sweepFloor);
        }

        /** Keeps the levels of what an operation changed in place, or forgets them: {@link ChampollionJsonPointer.InPlaceChange}. */
        void changed(List<JsonValue> before, List<JsonValue> drafts, JsonValue removed, JsonValue added) {
            levels.changed(before, drafts, removed, added, maxDepth);
        }

        /** Forgets the containers {@code document}, the result of an operation, no longer holds, when it is time. */
        void sweep(JsonStructure document) {
            levels.sweepIfDue(document);
        }

        /** The number of sweeps of the levels kept so far. */
        int sweeps() {
            return levels.sweeps();
        }

        /** The references copied into the containers the operations changed, and into those {@code apply} returns. */
        long copied() {
            return drafts.copied();
        }

        /** The work done moving the items of the arrays the operations changed in place. */
        long steps() {
            return drafts.steps();
        }

        /** The number of containers whose levels are kept. */
        int remembered() {
            return levels.size();
        }

        /** The levels kept, for a test. */
        PatchLimits.KnownLevels knownLevels() {
            return levels;
        }

        void charge(JsonValue copied) {
            used += PatchLimits.size(copied, maxCopy - used);
            if (used > maxCopy) {
                throw new JsonException("JSON Patch refused: its copy operations insert more than " + maxCopy
                        + " characters of JSON (system property " + PatchLimits.MAX_COPY_SIZE + ")");
            }
        }

        /**
         * Refuses to put {@code value} at {@code path} when that nests the document deeper than the limit and the
         * value deeper than it sat where it comes from, {@code sourceLevel} tokens down: in the target for a copy or
         * a move, in the patch for an add or a replace. A copy of the whole document into its own deepest member
         * doubles the depth at each operation: four of them in a patch of a few kilobytes built thousands of levels,
         * and the next traversal overflowed the stack. A value that already sat as deep may still move or be copied
         * across a document built in memory deeper than the limit. The levels of a value are counted once per
         * {@code apply}: a value moved back and forth was walked whole at each move.
         *
         * <p>The level checked is at least 1, so levels capped at the limit tell whether the value passes it. A
         * scalar adds no level: it is never refused, even at a level past the limit of a document built deeper.</p>
         */
        void checkNesting(ChampollionJsonPointer path, int sourceLevel, JsonValue value) {
            int level = path.tokenCount();
            int inserted = level > sourceLevel ? PatchLimits.levels(value, maxDepth, levels) : 0;
            if (inserted > 0 && inserted > maxDepth - level) {
                throw new JsonException("JSON Patch refused: the operation at " + abbreviate(path.toString())
                        + " nests the document deeper than " + maxDepth + " levels (system property "
                        + NestingLimits.MAX_NESTING_DEPTH + ")");
            }
        }
    }

    /** {@code text}, cut after {@link #MESSAGE_TEXT_LENGTH} characters. */
    private static String abbreviate(String text) {
        if (text.length() <= MESSAGE_TEXT_LENGTH) return text;
        return text.substring(0, cutIndex(text, MESSAGE_TEXT_LENGTH)) + "...";
    }

    /**
     * The compact JSON text of {@code value}, cut after {@link #MESSAGE_TEXT_LENGTH} characters: the value of a
     * document may be shared many times over, and its whole text may be far larger than the document in memory.
     */
    private static String abbreviate(JsonValue value) {
        var out = new StringBuilder();
        render(value, out);
        if (out.length() <= MESSAGE_TEXT_LENGTH) return out.toString();
        out.setLength(cutIndex(out, MESSAGE_TEXT_LENGTH));
        return out.append("...").toString();
    }

    /**
     * Where to cut {@code text} to keep at most {@code length} characters: one earlier when the last one kept would
     * be the first half of a surrogate pair, so that the cut never leaves half a character.
     */
    private static int cutIndex(CharSequence text, int length) {
        return Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
    }

    /** Writes {@code value} into {@code out} and stops once {@code out} passes the length of a message. */
    private static void render(JsonValue value, StringBuilder out) {
        switch (value.getValueType()) {
            case OBJECT -> renderObject((JsonObject) value, out);
            case ARRAY -> renderArray((JsonArray) value, out);
            case STRING -> out.append(JsonStringEscaper.quote(clip(((JsonString) value).getString())));
            default -> out.append(value);
        }
    }

    private static void renderObject(JsonObject object, StringBuilder out) {
        out.append('{');
        boolean first = true;
        for (var member : object.entrySet()) {
            if (out.length() > MESSAGE_TEXT_LENGTH) return;
            if (!first) out.append(',');
            first = false;
            out.append(JsonStringEscaper.quote(clip(member.getKey()))).append(':');
            render(member.getValue(), out);
        }
        out.append('}');
    }

    private static void renderArray(JsonArray array, StringBuilder out) {
        out.append('[');
        boolean first = true;
        for (JsonValue item : array) {
            if (out.length() > MESSAGE_TEXT_LENGTH) return;
            if (!first) out.append(',');
            first = false;
            render(item, out);
        }
        out.append(']');
    }

    /** {@code text} cut one character past the length of a message, enough to show it was cut. */
    private static String clip(String text) {
        if (text.length() <= MESSAGE_TEXT_LENGTH) return text;
        return text.substring(0, cutIndex(text, MESSAGE_TEXT_LENGTH + 1));
    }

    /**
     * Value-by-value equality (RFC 6902 §4.6). For numbers, numeric comparison
     * (1 == 1.0). For containers, structural equivalence. For string/bool/null:
     * value identity equality.
     *
     * <p>The pairs of values still to compare are kept on a stack of their own: the comparison recursed once per
     * level, and two values built in memory deeper than the nesting limit overflowed the thread's stack
     * (BUG-20261210-162).</p>
     */
    static boolean equalsByValue(JsonValue a, JsonValue b) {
        Deque<JsonValue> pending = new ArrayDeque<>();
        pending.push(b);
        pending.push(a);
        while (!pending.isEmpty()) {
            JsonValue left = pending.pop();
            JsonValue right = pending.pop();
            if (!sameShape(left, right, pending)) return false;
        }
        return true;
    }

    /**
     * Whether {@code a} and {@code b} may be equal: equal scalars, or containers of the same type and size whose
     * children, pushed onto {@code pending} by pairs, are still to compare.
     */
    // Identity on purpose: the same value is equal to itself, without walking it.
    @SuppressWarnings("ReferenceEquality")
    private static boolean sameShape(JsonValue a, JsonValue b, Deque<JsonValue> pending) {
        if (a == b) return true;
        if (a.getValueType() != b.getValueType()) return false;
        return switch (a.getValueType()) {
            case OBJECT -> pushMembers((JsonObject) a, (JsonObject) b, pending);
            case ARRAY -> pushItems((JsonArray) a, (JsonArray) b, pending);
            case STRING, NUMBER -> a.equals(b);
            case TRUE, FALSE, NULL -> true;
        };
    }

    private static boolean pushMembers(JsonObject a, JsonObject b, Deque<JsonValue> pending) {
        if (a.size() != b.size()) return false;
        for (var e : a.entrySet()) {
            JsonValue other = b.get(e.getKey());
            if (other == null) return false;
            pending.push(other);
            pending.push(e.getValue());
        }
        return true;
    }

    private static boolean pushItems(JsonArray a, JsonArray b, Deque<JsonValue> pending) {
        if (a.size() != b.size()) return false;
        for (int i = a.size() - 1; i >= 0; i--) {
            pending.push(b.get(i));
            pending.push(a.get(i));
        }
        return true;
    }

    private ChampollionJsonPointer pointerOf(JsonObject op, String memberName) {
        return new ChampollionJsonPointer(requireString(op, memberName));
    }

    private static JsonValue requireMember(JsonObject op, String name) {
        JsonValue v = op.get(name);
        if (v == null) throw new JsonException("Patch op missing required member '" + name + "'");
        return v;
    }

    private static String requireString(JsonObject op, String name) {
        JsonValue v = requireMember(op, name);
        if (!(v instanceof JsonString s)) {
            throw new JsonException("Member '" + name + "' must be a string");
        }
        return s.getString();
    }
}
