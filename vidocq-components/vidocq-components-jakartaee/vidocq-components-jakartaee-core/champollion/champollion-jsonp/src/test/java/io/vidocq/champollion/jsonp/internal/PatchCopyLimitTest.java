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

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.StringReader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261206-107: a {@code copy} inserts its value by reference, so a patch of a kilobyte that copies an array into
 * itself again and again names a document of billions of values, which every later traversal visits. The values one
 * {@code apply} copies are bounded; a failing {@code test} no longer writes both whole values in its message.
 */
class PatchCopyLimitTest {

    private static final String LIMIT = PatchLimits.MAX_COPY_SIZE;

    private static JsonStructure read(String s) {
        try (var r = Json.createReader(new StringReader(s))) {
            return r.read();
        }
    }

    /**
     * {@code count} times {@code {"op":"copy","from":"/z","path":"/z/-"}}: each appends the array {@code /z} to itself,
     * so that the text of {@code [0]} grows to {@code 4 * 2^count - 1} characters, and the copies sum to
     * {@code 4 * (2^count - 1) - count}.
     */
    private static ChampollionJsonPatch doublings(int count) {
        JsonArrayBuilder ops = Json.createArrayBuilder();
        for (int i = 0; i < count; i++) {
            ops.add(Json.createObjectBuilder().add("op", "copy").add("from", "/z").add("path", "/z/-"));
        }
        return new ChampollionJsonPatch(ops.build());
    }

    private static ChampollionJsonPatch copyTwice(String from) {
        return new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"copy\",\"from\":\"" + from + "\",\"path\":\"/c\"},"
                + "{\"op\":\"copy\",\"from\":\"" + from + "\",\"path\":\"/d\"}]"));
    }

    @Test
    void aPatchThatDoublesAnArrayAgainAndAgainIsRefused() {
        var doc = read("{\"z\":[0]}");
        var patch = doublings(40);
        var e = assertThrows(JsonException.class, () -> patch.apply(doc));
        assertTrue(e.getMessage().contains(LIMIT), e.getMessage());
    }

    @Test
    void copiesWithinTheLimitApply() {
        JsonObject result = doublings(10).apply((JsonObject) read("{\"z\":[0]}"));
        assertEquals(4 * 1024 - 1, result.getJsonArray("z").toString().length());
    }

    /** The size of a value is the length of its compact JSON text: a string of n characters weighs n + 2. */
    @Test
    void theDefaultLimitIsAMillionCharactersOfJson() {
        assertEquals(1_000_000L, PatchLimits.DEFAULT_MAX_COPY_SIZE);
        var doc = Json.createObjectBuilder()
                .add("fits", "x".repeat(999_998))
                .add("over", "x".repeat(999_999))
                .build();
        var fits = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"copy\",\"from\":\"/fits\",\"path\":\"/c\"}]"));
        assertEquals(999_998, fits.apply(doc).getString("c").length());
        var over = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"copy\",\"from\":\"/over\",\"path\":\"/c\"}]"));
        assertThrows(JsonException.class, () -> over.apply(doc));
    }

    /** The limit holds for one {@code apply}, every copy of it summed; each {@code apply} starts again. */
    @Test
    void theCopiesOfOneApplyAreSummed() {
        // [1,{"a":true}] is 14 characters: two copies are 28.
        var doc = read("{\"v\":[1,{\"a\":true}]}");
        withProperty(LIMIT, "28", () -> {
            JsonObject twice = copyTwice("/v").apply((JsonObject) doc);
            assertEquals(twice.get("v"), twice.get("d"));
            JsonObject again = copyTwice("/v").apply((JsonObject) doc);
            assertEquals(again.get("v"), again.get("c"));
        });
        withProperty(LIMIT, "27", () -> assertThrows(JsonException.class, () -> copyTwice("/v").apply(doc)));
    }

    @Test
    void theSystemPropertyRaisesTheLimit() {
        var doc = read("{\"z\":[0]}");
        assertThrows(JsonException.class, () -> doublings(20).apply(doc));
        withProperty(LIMIT, "10000000", () -> {
            JsonObject result = doublings(20).apply((JsonObject) doc);
            assertEquals(4 * (1 << 20) - 1, result.getJsonArray("z").toString().length());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "many"})
    void aSystemPropertyThatIsNoPositiveNumberLeavesTheDefault(String value) {
        var doc = read("{\"z\":[0]}");
        withProperty(LIMIT, value, () -> assertThrows(JsonException.class, () -> doublings(20).apply(doc)));
    }

    /** The size of a copied value is measured without recursion: a deep value does not overflow the stack. */
    @Test
    void aDeepValueIsMeasuredWithoutRecursion() {
        JsonValue deep = JsonValue.EMPTY_JSON_ARRAY;
        for (int i = 0; i < 200_000; i++) deep = Json.createArrayBuilder().add(deep).build();
        JsonObject doc = Json.createObjectBuilder().add("d", deep).build();
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"copy\",\"from\":\"/d\",\"path\":\"/c\"}]"));
        assertSame(deep, patch.apply(doc).get("c"));
    }

    @Test
    void moveAddAndReplaceAreNotCounted() {
        var doc = read("{\"v\":[1,{\"a\":true}]}");
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"add\",\"path\":\"/a\",\"value\":[1,2,3]},"
                + "{\"op\":\"replace\",\"path\":\"/a\",\"value\":[4,5,6]},"
                + "{\"op\":\"move\",\"from\":\"/v\",\"path\":\"/w\"}]"));
        withProperty(LIMIT, "1", () -> {
            JsonObject result = patch.apply((JsonObject) doc);
            assertEquals(read("[4,5,6]"), result.get("a"));
            assertEquals(read("[1,{\"a\":true}]"), result.get("w"));
        });
    }

    @Test
    void aFailingTestNamesBothValuesWhenTheyAreShort() {
        var doc = read("{\"a\":1}");
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"test\",\"path\":\"/a\",\"value\":2}]"));
        var e = assertThrows(JsonException.class, () -> patch.apply(doc));
        assertEquals("Test op failed at /a: expected 2, got 1", e.getMessage());
    }

    @Test
    void aFailingTestShortensLongValuesInItsMessage() {
        // Within the default limit, 17 doublings name an array of half a million characters.
        JsonObject doc = doublings(17).apply((JsonObject) read("{\"z\":[0]}"));
        var patch = new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"test\",\"path\":\"/z\",\"value\":{\"k\":\""
                + "x".repeat(10_000) + "\"}}]"));
        var e = assertThrows(JsonException.class, () -> patch.apply(doc));
        String message = e.getMessage();
        assertTrue(message.length() < 300, message);
        assertTrue(message.startsWith("Test op failed at /z: expected {\"k\":\"xxx"), message);
        assertTrue(message.contains("..., got [0,[0],[0,[0]],"), message);
        assertTrue(message.endsWith("..."), message);
    }

    private static void withProperty(String name, String value, Runnable action) {
        String before = System.getProperty(name);
        System.setProperty(name, value);
        try {
            action.run();
        } finally {
            if (before == null) System.clearProperty(name);
            else System.setProperty(name, before);
        }
    }
}
