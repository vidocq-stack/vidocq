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
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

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
    static int levels(JsonValue value, int cap, KnownLevels known) {
        if (!isContainer(value)) return 0;
        Integer cached = known.get(value);
        if (cached != null) return cached;
        Deque<Walk> walks = new ArrayDeque<>();
        walks.push(new Walk(value));
        while (true) {
            Walk top = walks.getFirst();
            JsonValue child = top.nextUnknownContainer(known);
            if (child != null && walks.size() >= cap) {
                // The child would sit past the cap: so does the value. Its deepest children are not counted.
                known.put(value, cap, 0);
                return cap;
            }
            if (child != null) {
                walks.push(new Walk(child));
            } else {
                walks.pop();
                int levels = Math.min(cap, top.deepest + 1);
                known.put(top.value, levels, top.atDeepest);
                if (walks.isEmpty()) return levels;
                walks.getFirst().fold(levels);
            }
        }
    }

    private static boolean isContainer(JsonValue value) {
        JsonValue.ValueType type = value.getValueType();
        return type == JsonValue.ValueType.OBJECT || type == JsonValue.ValueType.ARRAY;
    }

    /**
     * A container {@link #levels} is walking: its children not looked at yet, the most levels of those seen, and how
     * many of them have that many.
     */
    private static final class Walk {
        private final JsonValue value;
        private final Iterator<JsonValue> children;
        private int deepest;
        private int atDeepest;

        Walk(JsonValue value) {
            this.value = value;
            this.children = value instanceof JsonObject object ? object.values().iterator()
                    : ((JsonArray) value).iterator();
        }

        /** The next child that is a container not known yet; the others are folded in on the way. */
        JsonValue nextUnknownContainer(KnownLevels known) {
            while (children.hasNext()) {
                JsonValue child = children.next();
                Integer levels = isContainer(child) ? known.get(child) : Integer.valueOf(0);
                if (levels == null) return child;
                fold(levels);
            }
            return null;
        }

        void fold(int levels) {
            if (levels > deepest) {
                deepest = levels;
                atDeepest = 1;
            } else if (levels == deepest) {
                atDeepest++;
            }
        }
    }

    /**
     * The levels of the containers one {@code apply} has walked, by identity, for {@link PatchLimits#levels}
     * (BUG-20261210-63). A container stays until an operation replaces it ({@link #changed}) or a sweep no longer finds
     * it in the document.
     * An operation that removes or replaces a container, or the whole document, drops it without rebuilding it: kept,
     * each version of a wide object moved, then dropped, stayed in memory until {@code apply} returned.
     *
     * <p>A sweep keeps the containers the document holds and forgets the others. It runs once the containers walked
     * since the previous sweep hold more values than the sweep before it weighed, and more than the floor: what the
     * cache keeps beyond the document is at most what was walked since the last sweep plus what the document held
     * then. A sweep weighs each container it goes through {@link #SWEEP_CONTAINER_WEIGHT} values more than its
     * children: it puts each one in an identity set, at 40 to 100 ns, where a walk that finds a container in the cache
     * takes 1 to 2 ns per value. Counted this way, sweeps cost, in values, no more than the walks before them and the
     * operations that grew the document; in time, a small factor more.</p>
     */
    static final class KnownLevels {
        /** The fewest values walked that call for the first sweep, and for each one after it. */
        static final long SWEEP_FLOOR = 65_536;

        /** What a sweep adds to the children of each container it goes through, in values. */
        static final long SWEEP_CONTAINER_WEIGHT = 32;

        private final long floor;
        /**
         * Each container's levels, in the high half of its entry ({@link #entry}), and in the low half a lower bound on
         * the number of its children that make them: those of one level less, or more under the cap
         * (BUG-20261211-33). The bound lets a change keep the levels of a wide container whose deepest child got
         * shallower while another is as deep, without walking it.
         */
        private IdentityHashMap<JsonValue, Long> levels = new IdentityHashMap<>();
        /** The containers walked since the last sweep, each counted once and once per child. */
        private long walked;
        /** {@link #walked} past this calls for a sweep: what the last sweep weighed, or the floor. */
        private long sweepAt;
        private int sweeps;

        /** With {@code floor}, {@link #SWEEP_FLOOR} but in a test that sweeps a small document. */
        KnownLevels(long floor) {
            this.floor = floor;
            this.sweepAt = floor;
        }

        Integer get(JsonValue container) {
            Long entry = levels.get(container);
            return entry == null ? null : levelsIn(entry);
        }

        /** The bound kept on the deepest children of {@code container}, for a test; 0 when its levels are not kept. */
        int deepest(JsonValue container) {
            Long entry = levels.get(container);
            return entry == null ? 0 : deepestIn(entry);
        }

        /** Keeps {@code count} levels for {@code container}, of which {@code deepest} children are one level less. */
        void put(JsonValue container, int count, int deepest) {
            levels.put(container, entry(count, deepest));
            walked += 1L + children(container).size();
        }

        /** No value: a remove puts none, an add to an array takes none out. */
        private static final int NONE = -1;

        /** Levels that cannot be told. */
        private static final long UNKNOWN = -1L;

        /** Levels that cannot be told, but are no more than before the change. */
        private static final long NOT_RAISED = -2L;

        private static long entry(int count, int deepest) {
            return ((long) count << Integer.SIZE) | Integer.toUnsignedLong(deepest);
        }

        private static int levelsIn(long entry) {
            return (int) (entry >>> Integer.SIZE);
        }

        private static int deepestIn(long entry) {
            return (int) entry;
        }

        /**
         * Keeps the levels of the drafts an operation changed in place, from the root down to the one it changed,
         * when they can be told from the levels known before and those of the values taken out and put in; forgets
         * them otherwise, and forgets each container a draft replaced: the first line, before a sweep
         * (BUG-20261210-65). Forgotten, a wide container changed then moved one level down was walked whole at each
         * move. The levels are told without walking the container: putting in a value never lowers them, taking out
         * one never raises them, and lowers them only when it was the last of the deepest, which the bound on the
         * deepest children of each entry tells (BUG-20261211-33). {@code added}, when the change needs its levels,
         * is walked ({@link PatchLimits#levels}): a value of the patch costs its own text, a moved or copied one was
         * mostly walked already.
         *
         * @see ChampollionJsonPointer.InPlaceChange
         */
        void changed(List<JsonValue> before, List<JsonValue> drafts, JsonValue removed, JsonValue added, int cap) {
            long[] after = levelsAfter(before, drafts, removed, added, cap);
            for (int i = 0; i < before.size(); i++) {
                JsonValue old = before.get(i);
                if (i < after.length) {
                    keep(old, drafts.get(i), after[i]);
                } else {
                    levels.remove(old);
                }
            }
        }

        /**
         * The entry of each draft once changed, from the root down, {@link #UNKNOWN} or {@link #NOT_RAISED} where its
         * levels cannot be told. A container whose child changed takes that child out with its levels before, and
         * puts it back in with its levels after.
         */
        private long[] levelsAfter(List<JsonValue> before, List<JsonValue> drafts, JsonValue removed,
                                   JsonValue added, int cap) {
            int count = drafts.size();
            long[] after = new long[count];
            if (count == 0) return after;
            Long changed = levels.get(before.get(count - 1));
            after[count - 1] = changed == null ? UNKNOWN : putIn(takeOut(changed, levelsOf(removed)),
                    levelsIn(changed), levelsOrWalk(added, cap), cap);
            for (int i = count - 2; i >= 0; i--) {
                Long parent = levels.get(before.get(i));
                long child = after[i + 1];
                if (parent == null || child == UNKNOWN) {
                    after[i] = UNKNOWN;
                } else {
                    // A child not raised, of levels not told, is not counted among the deepest any more.
                    after[i] = putIn(takeOut(parent, get(before.get(i + 1))), levelsIn(parent),
                            child == NOT_RAISED ? NONE : levelsIn(child), cap);
                }
            }
            return after;
        }

        /**
         * The entry {@code entry} once a child of {@code child} levels is taken out: {@link #NONE} for no child,
         * {@code null} when they are not known, which may be the deepest. The levels stay while another child
         * makes them; once none is known to, they are {@link #NOT_RAISED}. A container keeps its own level.
         */
        private static long takeOut(long entry, Integer child) {
            int count = levelsIn(entry);
            int deepest = deepestIn(entry);
            if (child != null && (child == NONE || child < count - 1)) return entry;
            if (count <= 1) return entry(count, Math.max(0, deepest - 1));
            return deepest > 1 ? entry(count, deepest - 1) : NOT_RAISED;
        }

        /**
         * {@code state}, an entry or {@link #NOT_RAISED} from levels {@code before}, once a child of {@code child}
         * levels is put in ({@link #NONE} for no child). A child deeper than the levels raises them, and is the only
         * one to make them; one as deep as the deepest makes them too, and the levels are those before.
         */
        private static long putIn(long state, int before, int child, int cap) {
            if (child == NONE) return state;
            int count = state == NOT_RAISED ? before : levelsIn(state);
            int raised = Math.min(cap, child + 1);
            if (raised > count) return entry(raised, 1);
            if (child < count - 1) return state;
            return state == NOT_RAISED ? entry(count, 1) : entry(count, deepestIn(state) + 1);
        }

        /** Forgets {@code old} when {@code draft} replaced it, and keeps the entry {@code after} for the draft, if told. */
        // Identity on purpose: a draft that is not the container it copies replaced it.
        @SuppressWarnings("ReferenceEquality")
        private void keep(JsonValue old, JsonValue draft, long after) {
            if (draft != old) levels.remove(old);
            if (after < 0) {
                levels.remove(draft);
            } else {
                levels.put(draft, after);
            }
        }

        /** The levels of a value: none for {@link #NONE}, 0 for a scalar, those known for a container, else {@code null}. */
        private Integer levelsOf(JsonValue value) {
            if (value == null) return NONE;
            return value instanceof JsonStructure ? get(value) : Integer.valueOf(0);
        }

        private Integer levelsOrWalk(JsonValue value, int cap) {
            Integer known = levelsOf(value);
            return known != null ? known : Integer.valueOf(PatchLimits.levels(value, cap, this));
        }

        int size() {
            return levels.size();
        }

        /** The number of sweeps so far. */
        int sweeps() {
            return sweeps;
        }

        /**
         * Keeps only the containers {@code root} holds, when enough was walked since the last sweep. The walk goes
         * through each container of the document once, by identity, with its own stack, and asks no value its type.
         */
        void sweepIfDue(JsonStructure root) {
            if (walked <= sweepAt) return;
            IdentityHashMap<JsonValue, Long> kept = new IdentityHashMap<>();
            Set<JsonValue> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            Deque<JsonValue> pending = new ArrayDeque<>();
            seen.add(root);
            pending.push(root);
            long values = 0;
            while (!pending.isEmpty()) {
                JsonValue container = pending.pop();
                Long entry = levels.get(container);
                if (entry != null) kept.put(container, entry);
                Collection<JsonValue> children = children(container);
                values += SWEEP_CONTAINER_WEIGHT + children.size();
                for (JsonValue child : children) {
                    if (child instanceof JsonStructure && seen.add(child)) pending.push(child);
                }
            }
            levels = kept;
            walked = 0;
            sweeps++;
            sweepAt = Math.max(floor, values);
        }

        private static Collection<JsonValue> children(JsonValue container) {
            if (container instanceof JsonObject object) return object.values();
            if (container instanceof JsonArray array) return array;
            return List.of();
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
