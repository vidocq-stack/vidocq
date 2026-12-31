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
import jakarta.json.JsonPointer;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable {@link JsonPointer} implementation conforming to RFC 6901.
 *
 * <p>Format: "" (whole document), or {@code /token/token/...} where each token
 * has its '~' escaped as {@code ~0} and its '/' as {@code ~1}. For arrays, a
 * token is either a decimal index without a leading zero (except "0"), or '-'
 * which denotes the index immediately after the last one (append).</p>
 *
 * <p>Mutation methods ({@code add}, {@code replace}, {@code remove}) return a
 * <em>new</em> {@link JsonStructure}: the original instance is never modified
 * (consistent with the immutability of {@link ChampollionJsonObject} and
 * {@link ChampollionJsonArray}).</p>
 */
public final class ChampollionJsonPointer implements JsonPointer {

    private final String raw;
    private final List<String> tokens;
    private final JsonException parseError;

    /**
     * Maximum number of reference tokens: it bounded the recursion of the mutations, which no longer recurse
     * (BUG-20261210-63), and still bounds the walk of one pointer.
     */
    private static final int MAX_TOKENS = 10_000;

    /** Message of a pointer that steps into a string, a number, a boolean or null. */
    private static final String NOT_STRUCTURAL = "Cannot navigate into non-structural value";

    public ChampollionJsonPointer(String pointer) {
        if (pointer == null) throw new IllegalArgumentException("pointer is null");
        if (!pointer.isEmpty() && pointer.charAt(0) != '/') {
            throw new JsonException("JSON Pointer must be empty or start with '/'");
        }
        this.raw = pointer;
        // Spec interpretation: RFC 6901 §3 reserves `~0`/`~1`; a malformed `~n`
        // is technically invalid, but the 2.1 TCK
        // (PointerResolve.testResolvePathWithUnencodedTilde) tolerates this and
        // only expects the exception at resolution time.
        // We therefore defer the parsing error to `getValue()` and friends.
        List<String> parsed;
        JsonException err = null;
        try {
            parsed = parse(pointer);
        } catch (JsonException e) {
            parsed = List.of();
            err = e;
        }
        this.tokens = parsed;
        this.parseError = err;
    }

    private void requireValidPointer() {
        if (parseError != null) throw parseError;
    }

    private static List<String> parse(String pointer) {
        if (pointer.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        int len = pointer.length();
        var sb = new StringBuilder();
        // Skip the initial '/'.
        int i = 1;
        while (i < len) {
            char c = pointer.charAt(i);
            if (c == '/') {
                out.add(sb.toString());
                sb.setLength(0);
                // Cap the number of tokens. A '/' always starts one more token, so MAX_TOKENS tokens before it make
                // one too many: the check after the add let MAX_TOKENS + 1 through.
                if (out.size() >= MAX_TOKENS) throw new JsonException("JSON Pointer too deep: more than " + MAX_TOKENS + " tokens");
            } else if (c == '~') {
                if (i + 1 >= len) throw new JsonException("Unfinished escape in JSON Pointer");
                i++;
                sb.append(unescape(pointer.charAt(i)));
            } else {
                sb.append(c);
            }
            i++;
        }
        out.add(sb.toString());
        return List.copyOf(out);
    }

    /** RFC 6901 §4: {@code ~0} is {@code ~}, {@code ~1} is {@code /}, any other escape is invalid. */
    private static char unescape(char escaped) {
        return switch (escaped) {
            case '0' -> '~';
            case '1' -> '/';
            default -> throw new JsonException("Invalid escape '~" + escaped + "' in JSON Pointer");
        };
    }

    // ===== Lookup =====

    @Override public JsonValue getValue(JsonStructure target) {
        requireValidPointer();
        JsonValue cur = target;
        for (String tok : tokens) {
            cur = step(cur, tok, /*allowDash*/ false);
        }
        return cur;
    }

    @Override public boolean containsValue(JsonStructure target) {
        if (parseError != null) return false;
        try {
            JsonValue cur = target;
            for (String tok : tokens) {
                cur = stepOrNull(cur, tok);
                if (cur == null) return false;
            }
            return true;
        } catch (Exception _) {
            return false;
        }
    }

    private static JsonValue step(JsonValue cur, String tok, boolean allowDash) {
        if (cur instanceof JsonObject obj) {
            if (!obj.containsKey(tok)) {
                throw new JsonException("Member '" + tok + "' not found");
            }
            return obj.get(tok);
        }
        if (cur instanceof JsonArray arr) {
            int idx = parseIndex(tok, arr.size(), allowDash);
            if (idx == arr.size()) {
                throw new JsonException("Array index '-' is only valid for insertion");
            }
            return arr.get(idx);
        }
        throw new JsonException(NOT_STRUCTURAL);
    }

    private static JsonValue stepOrNull(JsonValue cur, String tok) {
        if (cur instanceof JsonObject obj) {
            return obj.get(tok);
        }
        if (cur instanceof JsonArray arr) {
            try {
                int idx = parseIndex(tok, arr.size(), /*allowDash*/ false);
                if (idx >= arr.size()) return null;
                return arr.get(idx);
            } catch (Exception _) {
                return null;
            }
        }
        return null;
    }

    private static int parseIndex(String tok, int size, boolean allowDash) {
        if ("-".equals(tok)) {
            if (!allowDash) throw new JsonException("Array index '-' invalid here");
            return size;
        }
        if (tok.isEmpty()) throw new JsonException("Empty array index");
        // RFC 6901 §4: no leading zeros (except "0").
        if (tok.length() > 1 && tok.charAt(0) == '0') {
            throw new JsonException("Leading zeros not allowed in array index: " + tok);
        }
        for (int i = 0; i < tok.length(); i++) {
            char c = tok.charAt(i);
            if (c < '0' || c > '9') throw new JsonException("Invalid array index: " + tok);
        }
        int idx;
        try {
            idx = Integer.parseInt(tok);
        } catch (NumberFormatException e) {
            // digits only, so past int: no array holds that many items
            throw new JsonException("Array index out of bounds: " + tok, e);
        }
        if (idx > size) throw new JsonException("Array index out of bounds: " + idx);
        return idx;
    }

    // ===== Mutations (return NEW structure) =====

    @Override public <T extends JsonStructure> T add(T target, JsonValue value) {
        return mutate(target, Op.ADD, value);
    }

    @Override public <T extends JsonStructure> T replace(T target, JsonValue value) {
        return mutate(target, Op.REPLACE, value);
    }

    @Override public <T extends JsonStructure> T remove(T target) {
        return mutate(target, Op.REMOVE, null);
    }

    /** What a JSON Patch is told of each change it makes in place, to keep the levels it counted (BUG-20261210-65). */
    @FunctionalInterface
    interface InPlaceChange {
        /**
         * @param before  the containers on the way down, the root first, as they were before the change
         * @param drafts  the drafts that now stand at the same places: each is the container of {@code before} at the
         *                same index or a draft copy of it; empty when the change replaced the whole document
         * @param removed the value the change took out of the last draft, {@code null} when none
         * @param added   the value the change put into it, or in place of the whole document; {@code null} for a remove
         */
        void changed(List<JsonValue> before, List<JsonValue> drafts, JsonValue removed, JsonValue added);
    }

    /**
     * {@link #add(JsonStructure, JsonValue)} for a JSON Patch: changes in place the drafts of {@code drafts}, making
     * one of each container on the way that is none yet (BUG-20261210-65), and tells {@code changed} what it did.
     * Returns the root, which may be a draft.
     */
    JsonStructure addInPlace(JsonStructure target, JsonValue value, PatchDrafts drafts, InPlaceChange changed) {
        return mutateInPlace(target, Op.ADD, value, drafts, changed);
    }

    /** {@link #replace(JsonStructure, JsonValue)} for a JSON Patch, as {@link #addInPlace}. */
    JsonStructure replaceInPlace(JsonStructure target, JsonValue value, PatchDrafts drafts, InPlaceChange changed) {
        return mutateInPlace(target, Op.REPLACE, value, drafts, changed);
    }

    /** {@link #remove(JsonStructure)} for a JSON Patch, as {@link #addInPlace}. */
    JsonStructure removeInPlace(JsonStructure target, PatchDrafts drafts, InPlaceChange changed) {
        return mutateInPlace(target, Op.REMOVE, null, drafts, changed);
    }

    private enum Op { ADD, REPLACE, REMOVE }

    @SuppressWarnings("unchecked")
    private <T extends JsonStructure> T mutate(T target, Op op, JsonValue value) {
        requireValidPointer();
        if (tokens.isEmpty()) return (T) newRoot(op, value);
        return (T) mutateAlong(target, op, value);
    }

    /** Empty pointer: the value replaces the whole document (add, replace); the document cannot be removed. */
    private static JsonStructure newRoot(Op op, JsonValue value) {
        if (op == Op.REMOVE) throw new JsonException("Cannot remove root document");
        if (!(value instanceof JsonStructure s)) throw new JsonException("Root replacement must be object or array");
        return s;
    }

    /** The number of reference tokens: the level, below the root, of the value this pointer names. */
    int tokenCount() {
        return tokens.size();
    }

    /**
     * Walks down to the parent of the last token, mutates it, then builds each container on the way back up with its
     * new child. The walk keeps the containers in a list, not in stack frames: a pointer of thousands of tokens into
     * a document built in memory recursed once per token and overflowed the stack (BUG-20261210-63).
     */
    private JsonValue mutateAlong(JsonValue target, Op op, JsonValue value) {
        int last = tokens.size() - 1;
        List<JsonValue> parents = new ArrayList<>(last + 1);
        JsonValue current = target;
        for (int i = 0; i < last; i++) {
            parents.add(current);
            current = childOf(current, tokens.get(i));
        }
        JsonValue result = mutateLast(current, tokens.get(last), op, value);
        for (int i = last - 1; i >= 0; i--) {
            result = withChild(parents.get(i), tokens.get(i), result);
        }
        return result;
    }

    /**
     * Walks down to the parent of the last token, making a draft of each container on the way that is none yet and
     * putting it in place of the container in its parent, a draft already; then changes that parent in place. A
     * failure half way leaves drafts equal to what they replace: the patch that called fails whole.
     */
    // Identity on purpose: a draft that is not the child it copies takes its place.
    @SuppressWarnings("ReferenceEquality")
    private JsonStructure mutateInPlace(JsonStructure target, Op op, JsonValue value, PatchDrafts drafts,
                                        InPlaceChange changed) {
        requireValidPointer();
        if (tokens.isEmpty()) {
            JsonStructure root = newRoot(op, value);
            changed.changed(List.of(target), List.of(), null, value);
            return root;
        }
        int last = tokens.size() - 1;
        List<JsonValue> before = new ArrayList<>(last + 1);
        List<JsonValue> owned = new ArrayList<>(last + 1);
        before.add(target);
        JsonValue current = drafts.own(target);
        owned.add(current);
        for (int i = 0; i < last; i++) {
            String tok = tokens.get(i);
            JsonValue child = childOf(current, tok);
            JsonValue draft = drafts.own(child);
            // A pointer into a scalar fails at the next token: nothing to put in place.
            if (draft != child) setChild(current, tok, draft);
            before.add(child);
            owned.add(draft);
            current = draft;
        }
        String tok = tokens.get(last);
        JsonValue removed = switch (current) {
            case ChampollionJsonObject object when object.isDraft() ->
                    mutateMembers(object.draftMembers(), tok, op, value);
            case ChampollionJsonArray array when array.isDraft() ->
                    mutateItems(array.draftItems(), tok, op, value);
            default -> throw new JsonException(NOT_STRUCTURAL);
        };
        changed.changed(before, owned, removed, value);
        return (JsonStructure) owned.getFirst();
    }

    /** Puts {@code child} in place of {@code tok} in {@code parent}, a draft whose {@code tok} {@code childOf} checked. */
    private static void setChild(JsonValue parent, String tok, JsonValue child) {
        if (parent instanceof ChampollionJsonObject object) {
            object.draftMembers().put(tok, child);
        } else {
            ((ChampollionJsonArray) parent).draftItems().set(Integer.parseInt(tok), child);
        }
    }

    /** The member or item {@code tok} names in {@code current}, on the way down to the last token. */
    private static JsonValue childOf(JsonValue current, String tok) {
        if (current instanceof JsonObject obj) {
            JsonValue child = obj.get(tok);
            if (child == null) throw new JsonException("Member '" + tok + "' not found");
            return child;
        }
        if (current instanceof JsonArray arr) {
            int idx = parseIndex(tok, arr.size(), /*allowDash*/ false);
            if (idx >= arr.size()) throw new JsonException("Array index out of bounds: " + idx);
            return arr.get(idx);
        }
        throw new JsonException(NOT_STRUCTURAL);
    }

    /** A copy of {@code parent}, {@code childOf} checked already, with {@code child} in place of {@code tok}. */
    private static JsonValue withChild(JsonValue parent, String tok, JsonValue child) {
        if (parent instanceof JsonObject obj) {
            var copy = new LinkedHashMap<String, JsonValue>(obj);
            copy.put(tok, child);
            return ChampollionJsonObject.of(copy);
        }
        var copy = new ArrayList<JsonValue>((JsonArray) parent);
        copy.set(Integer.parseInt(tok), child);
        return ChampollionJsonArray.of(copy);
    }

    private static JsonValue mutateLast(JsonValue current, String tok, Op op, JsonValue value) {
        if (current instanceof JsonObject obj) {
            return mutateObject(obj, tok, op, value);
        }
        if (current instanceof JsonArray arr) {
            return mutateArray(arr, tok, op, value);
        }
        throw new JsonException(NOT_STRUCTURAL);
    }

    private static JsonValue mutateObject(JsonObject obj, String tok, Op op, JsonValue value) {
        var copy = new LinkedHashMap<String, JsonValue>(obj);
        mutateMembers(copy, tok, op, value);
        return ChampollionJsonObject.of(copy);
    }

    /** Applies {@code op} to {@code members}, a copy or a draft; returns the value it took out, or {@code null}. */
    private static JsonValue mutateMembers(Map<String, JsonValue> members, String tok, Op op, JsonValue value) {
        return switch (op) {
            case ADD -> members.put(tok, value);  // ADD replaces if already present (see RFC 6902 §4.1)
            case REPLACE -> {
                if (!members.containsKey(tok)) throw new JsonException("Cannot replace missing member: " + tok);
                yield members.put(tok, value);
            }
            case REMOVE -> {
                if (!members.containsKey(tok)) throw new JsonException("Cannot remove missing member: " + tok);
                yield members.remove(tok);
            }
        };
    }

    private static JsonValue mutateArray(JsonArray arr, String tok, Op op, JsonValue value) {
        var copy = new ArrayList<JsonValue>(arr.size() + 1);
        copy.addAll(arr);
        mutateItems(copy, tok, op, value);
        return ChampollionJsonArray.of(copy);
    }

    /** Applies {@code op} to {@code items}, a copy or a draft; returns the value it took out, or {@code null}. */
    private static JsonValue mutateItems(List<JsonValue> items, String tok, Op op, JsonValue value) {
        int idx;
        return switch (op) {
            case ADD -> {
                idx = parseIndex(tok, items.size(), /*allowDash*/ true);
                items.add(idx, value);
                yield null;
            }
            case REPLACE -> {
                idx = parseIndex(tok, items.size(), /*allowDash*/ false);
                if (idx >= items.size()) throw new JsonException("Cannot replace at index out of bounds: " + idx);
                yield items.set(idx, value);
            }
            case REMOVE -> {
                idx = parseIndex(tok, items.size(), /*allowDash*/ false);
                if (idx >= items.size()) throw new JsonException("Cannot remove at index out of bounds: " + idx);
                yield items.remove(idx);
            }
        };
    }

    @Override public boolean equals(Object o) {
        return (o instanceof ChampollionJsonPointer p) && raw.equals(p.raw);
    }

    @Override public int hashCode() { return raw.hashCode(); }

    @Override public String toString() { return raw; }
}
