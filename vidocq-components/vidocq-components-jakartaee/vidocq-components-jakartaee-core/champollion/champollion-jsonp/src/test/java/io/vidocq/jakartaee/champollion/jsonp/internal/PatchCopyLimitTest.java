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

    private static ChampollionJsonPatch copyOnce(String from) {
        return new ChampollionJsonPatch((JsonArray) read("[{\"op\":\"copy\",\"from\":\"" + from + "\",\"path\":\"/c\"}]"));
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
        var patch = copyTwice("/v");
        withProperty(LIMIT, "27", () -> assertThrows(JsonException.class, () -> patch.apply(doc)));
    }

    @Test
    void theSystemPropertyRaisesTheLimit() {
        var doc = read("{\"z\":[0]}");
        var patch = doublings(20);
        assertThrows(JsonException.class, () -> patch.apply(doc));
        withProperty(LIMIT, "10000000", () -> {
            JsonObject result = patch.apply((JsonObject) doc);
            assertEquals(4 * (1 << 20) - 1, result.getJsonArray("z").toString().length());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "many", "0x7fffffffffffffff", "#7fffffffffffffff", "1e9"})
    void aSystemPropertyThatIsNoPositiveDecimalNumberLeavesTheDefault(String value) {
        var doc = read("{\"z\":[0]}");
        var patch = doublings(20);
        withProperty(LIMIT, value, () -> assertThrows(JsonException.class, () -> patch.apply(doc)));
    }

    /** {@code Long.getLong} would read {@code 010} as eight and {@code 0x10} as sixteen; the property is decimal. */
    @Test
    void theSystemPropertyIsReadAsADecimalNumber() {
        // [1,2,3,4] is 9 characters: it fits ten, not eight.
        var nine = read("{\"v\":[1,2,3,4]}");
        var copyNine = copyOnce("/v");
        withProperty(LIMIT, "010", () -> assertEquals(nine.getValue("/v"), copyNine.apply(nine).getValue("/c")));
        withProperty(LIMIT, " 10 ", () -> assertEquals(nine.getValue("/v"), copyNine.apply(nine).getValue("/c")));
        withProperty(LIMIT, "8", () -> assertThrows(JsonException.class, () -> copyNine.apply(nine)));
        // [1,2,3,4,5,6,7,8] is 17 characters: hexadecimal 16 would refuse it, the default takes it.
        var seventeen = read("{\"v\":[1,2,3,4,5,6,7,8]}");
        var copySeventeen = copyOnce("/v");
        withProperty(LIMIT, "0x10", () -> assertEquals(seventeen.getValue("/v"),
                copySeventeen.apply(seventeen).getValue("/c")));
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

    /** A cut that falls inside a surrogate pair keeps neither half: the message holds no half character. */
    @Test
    void aFailingTestNeverCutsACharacterInHalf() {
        String emoji = "😀";
        // The path "/" + 98 letters is 99 characters, and so is the quote + 98 letters of the value: the pair of the
        // emoji that follows falls across the cut at 100.
        String key = "a".repeat(98) + emoji + "b";
        JsonObject doc = Json.createObjectBuilder().add(key, "a".repeat(98) + emoji + "bbb").build();
        var patch = new ChampollionJsonPatch(Json.createArrayBuilder()
                .add(Json.createObjectBuilder().add("op", "test").add("path", "/" + key).add("value", 2))
                .build());
        var e = assertThrows(JsonException.class, () -> patch.apply(doc));
        String message = e.getMessage();
        assertEquals("Test op failed at /" + "a".repeat(98) + "...: expected 2, got \"" + "a".repeat(98) + "...",
                message);
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < message.length() && Character.isLowSurrogate(message.charAt(i + 1)), message);
            }
            if (Character.isLowSurrogate(c)) {
                assertTrue(i > 0 && Character.isHighSurrogate(message.charAt(i - 1)), message);
            }
        }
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
