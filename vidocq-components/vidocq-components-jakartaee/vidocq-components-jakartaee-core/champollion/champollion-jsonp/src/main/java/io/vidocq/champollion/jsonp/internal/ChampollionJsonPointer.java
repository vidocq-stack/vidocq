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
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonPointer;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;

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
     * Maximum number of reference tokens (audit F-11): it bounded the recursion of the mutations, which no longer
     * recurse (BUG-20261210-63), and still bounds the walk of one pointer.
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
                // Security audit F-11: cap the number of tokens. A '/' always starts one more token, so MAX_TOKENS
                // tokens before it make one too many: the check after the add let MAX_TOKENS + 1 through.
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
        int idx = Integer.parseInt(tok);
        if (idx > size) throw new JsonException("Array index out of bounds: " + idx);
        return idx;
    }

    // ===== Mutations (return NEW structure) =====

    @Override public <T extends JsonStructure> T add(T target, JsonValue value) {
        return mutate(target, Op.ADD, value, NOT_TOLD);
    }

    @Override public <T extends JsonStructure> T replace(T target, JsonValue value) {
        return mutate(target, Op.REPLACE, value, NOT_TOLD);
    }

    @Override public <T extends JsonStructure> T remove(T target) {
        return mutate(target, Op.REMOVE, null, NOT_TOLD);
    }

    /** {@link #add(JsonStructure, JsonValue)}, handing each container of {@code target} it rebuilds to {@code replaced}. */
    <T extends JsonStructure> T add(T target, JsonValue value, Consumer<JsonValue> replaced) {
        return mutate(target, Op.ADD, value, replaced);
    }

    /** {@link #replace(JsonStructure, JsonValue)}, handing each container it rebuilds to {@code replaced}. */
    <T extends JsonStructure> T replace(T target, JsonValue value, Consumer<JsonValue> replaced) {
        return mutate(target, Op.REPLACE, value, replaced);
    }

    /** {@link #remove(JsonStructure)}, handing each container it rebuilds to {@code replaced}. */
    <T extends JsonStructure> T remove(T target, Consumer<JsonValue> replaced) {
        return mutate(target, Op.REMOVE, null, replaced);
    }

    private enum Op { ADD, REPLACE, REMOVE }

    /** Told of no replaced container: the mutations of the public API. */
    private static final Consumer<JsonValue> NOT_TOLD = _ -> { };

    @SuppressWarnings("unchecked")
    private <T extends JsonStructure> T mutate(T target, Op op, JsonValue value, Consumer<JsonValue> replaced) {
        requireValidPointer();
        if (tokens.isEmpty()) {
            // Empty pointer = replace the whole document (add/replace) or forbidden (remove).
            if (op == Op.REMOVE) throw new JsonException("Cannot remove root document");
            if (!(value instanceof JsonStructure s)) throw new JsonException("Root replacement must be object or array");
            replaced.accept(target);
            return (T) s;
        }
        return (T) mutateAlong(target, op, value, replaced);
    }

    /** The number of reference tokens: the level, below the root, of the value this pointer names. */
    int tokenCount() {
        return tokens.size();
    }

    /**
     * Walks down to the parent of the last token, mutates it, then builds each container on the way back up with its
     * new child. The walk keeps the containers in a list, not in stack frames: a pointer of thousands of tokens into
     * a document built in memory recursed once per token and overflowed the stack (BUG-20261210-63). Once the new
     * document is built, each container it replaces, from the root down to the one the last token changed, is handed
     * to {@code replaced}.
     */
    private JsonValue mutateAlong(JsonValue target, Op op, JsonValue value, Consumer<JsonValue> replaced) {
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
        parents.add(current);
        parents.forEach(replaced);
        return result;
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
        switch (op) {
            case ADD -> copy.put(tok, value);  // ADD replaces if already present (see RFC 6902 §4.1)
            case REPLACE -> {
                if (!copy.containsKey(tok)) throw new JsonException("Cannot replace missing member: " + tok);
                copy.put(tok, value);
            }
            case REMOVE -> {
                if (!copy.containsKey(tok)) throw new JsonException("Cannot remove missing member: " + tok);
                copy.remove(tok);
            }
        }
        return ChampollionJsonObject.of(copy);
    }

    private static JsonValue mutateArray(JsonArray arr, String tok, Op op, JsonValue value) {
        int idx;
        switch (op) {
            case ADD -> {
                idx = parseIndex(tok, arr.size(), /*allowDash*/ true);
                var copy = new ArrayList<JsonValue>(arr.size() + 1);
                copy.addAll(arr);
                copy.add(idx, value);
                return ChampollionJsonArray.of(copy);
            }
            case REPLACE -> {
                idx = parseIndex(tok, arr.size(), /*allowDash*/ false);
                if (idx >= arr.size()) throw new JsonException("Cannot replace at index out of bounds: " + idx);
                var copy = new ArrayList<JsonValue>(arr);
                copy.set(idx, value);
                return ChampollionJsonArray.of(copy);
            }
            case REMOVE -> {
                idx = parseIndex(tok, arr.size(), /*allowDash*/ false);
                if (idx >= arr.size()) throw new JsonException("Cannot remove at index out of bounds: " + idx);
                var copy = new ArrayList<JsonValue>(arr);
                copy.remove(idx);
                return ChampollionJsonArray.of(copy);
            }
            default -> throw new IllegalStateException();
        }
    }

    @Override public boolean equals(Object o) {
        return (o instanceof ChampollionJsonPointer p) && raw.equals(p.raw);
    }

    @Override public int hashCode() { return raw.hashCode(); }

    @Override public String toString() { return raw; }
}
