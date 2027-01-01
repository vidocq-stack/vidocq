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
import jakarta.json.JsonPatch;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;

import java.util.LinkedHashSet;

/**
 * RFC 6902 §A.16 algorithm: diffing two {@link JsonStructure}s produces a
 * {@link JsonPatch} that, when applied to {@code source}, yields {@code target}.
 *
 * <p>Simple, correct approach (not optimal in patch size):</p>
 * <ul>
 *   <li>Objects: for each key in {@code source ∪ target}:
 *     <ul>
 *       <li>Missing from target → {@code remove}</li>
 *       <li>Missing from source → {@code add}</li>
 *       <li>Present in both but different values → recurse if both are
 *           structures, otherwise {@code replace}</li>
 *     </ul>
 *   </li>
 *   <li>Arrays: naive position-based approach. If sizes match, recurse element by
 *       element. Otherwise, replace everything. LCS / move optimizations are
 *       deferred (the result remains correct, just more verbose).</li>
 * </ul>
 *
 * <p>Invariant: {@code mergePatch(source, diff(source, target)).equals(target)}
 * if value-by-value equality is considered (see {@link ChampollionJsonPatch#equalsByValue}).</p>
 */
final class ChampollionJsonPatchDiff {

    private ChampollionJsonPatchDiff() {}

    static JsonPatch diff(JsonStructure source, JsonStructure target) {
        return diff(source, target, new PointerPath.Copied());
    }

    /**
     * {@link #diff(JsonStructure, JsonStructure)}, with {@code copied} counting the characters the pointers cost: a
     * pointer is the link of its parent and one token, and its text is written when something reads it
     * (BUG-20261219-36).
     */
    static JsonPatch diff(JsonStructure source, JsonStructure target, PointerPath.Copied copied) {
        var ops = new ChampollionJsonArrayBuilder();
        diffValue(Location.root(PointerPath.root(copied)), source, target, ops);
        return new ChampollionJsonPatch(ops.build());
    }

    /**
     * Emits what turns {@code source} into {@code target} at {@code pointer}. A pair of objects or of arrays is
     * compared while it is walked, and nothing is emitted for what is equal: each value is compared once, not once
     * more at each level above it. Other values are compared here, by value.
     */
    private static void diffValue(Location pointer, JsonValue source, JsonValue target,
                                  ChampollionJsonArrayBuilder ops) {
        switch (new Pair(source, target)) {
            case Pair(JsonObject so, JsonObject to) -> diffObject(pointer, so, to, ops);
            case Pair(JsonArray sa, JsonArray ta) -> diffArray(pointer, sa, ta, ops);
            // Different type or different scalar → replace
            default -> {
                if (!ChampollionJsonPatch.equalsByValue(source, target)) ops.add(replaceOp(pointer.path(), target));
            }
        }
    }

    /**
     * Where a value sits: the location of its parent and its token, written as a pointer only when an operation names
     * it, so that values that are equal cost no pointer at all.
     */
    private static final class Location {
        private final Location parent;
        private final String key;
        private PointerPath resolved;

        private Location(Location parent, String key) {
            this.parent = parent;
            this.key = key;
        }

        static Location root(PointerPath root) {
            Location location = new Location(null, null);
            location.resolved = root;
            return location;
        }

        Location child(String token) {
            return new Location(this, token);
        }

        PointerPath path() {
            if (resolved == null) resolved = parent.path().child(escape(key));
            return resolved;
        }

        /** Escape RFC 6901 inverse : {@code ~} → {@code ~0}, {@code /} → {@code ~1}. */
        private static String escape(String s) {
            return s.replace("~", "~0").replace("/", "~1");
        }
    }

    /** The two values compared at one pointer, deconstructed by structure type. */
    private record Pair(JsonValue source, JsonValue target) {}

    private static void diffObject(Location pointer, JsonObject source, JsonObject target,
                                   ChampollionJsonArrayBuilder ops) {
        var keys = new LinkedHashSet<String>(source.keySet());
        keys.addAll(target.keySet());
        for (String k : keys) {
            Location childPointer = pointer.child(k);
            boolean inS = source.containsKey(k);
            boolean inT = target.containsKey(k);
            if (inS && !inT) {
                ops.add(removeOp(childPointer.path()));
            } else if (!inS && inT) {
                ops.add(addOp(childPointer.path(), target.get(k)));
            } else {
                diffValue(childPointer, source.get(k), target.get(k), ops);
            }
        }
    }

    private static void diffArray(Location pointer, JsonArray source, JsonArray target,
                                  ChampollionJsonArrayBuilder ops) {
        // Simple approach: different sizes → emit a sequence of remove operations
        // (from the end) then add. Otherwise recurse position by position.
        int sn = source.size();
        int tn = target.size();
        int common = Math.min(sn, tn);
        for (int i = 0; i < common; i++) {
            diffValue(pointer.child(Integer.toString(i)), source.get(i), target.get(i), ops);
        }
        // Remove extra elements in source (from the end for stable indices).
        for (int i = sn - 1; i >= tn; i--) {
            ops.add(removeOp(pointer.child(Integer.toString(i)).path()));
        }
        // Add extra elements in target.
        for (int i = sn; i < tn; i++) {
            ops.add(addOp(pointer.child(Integer.toString(i)).path(), target.get(i)));
        }
    }

    private static JsonObject addOp(PointerPath path, JsonValue value) {
        return new ChampollionJsonObjectBuilder()
                .add("op", "add")
                .add("path", path)
                .add("value", value)
                .build();
    }

    private static JsonObject removeOp(PointerPath path) {
        return new ChampollionJsonObjectBuilder()
                .add("op", "remove")
                .add("path", path)
                .build();
    }

    private static JsonObject replaceOp(PointerPath path, JsonValue value) {
        return new ChampollionJsonObjectBuilder()
                .add("op", "replace")
                .add("path", path)
                .add("value", value)
                .build();
    }
}
