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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A set read from a document does not take more than a bounded number of distinct elements that share one hash
 * code: elements that are not {@link Comparable} and hash by content are searched one by one in their bin, so a
 * document that sends them all to one bin costs the square of its size.
 */
class SetElementsCollisionTest {

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    /** Every instance has the same hash code, as content-derived hash codes can be made to have. */
    public static final class Tag {
        public String id;

        public Tag() {
            // read from a document: the id is bound after it
        }

        @Override public boolean equals(Object o) { return o instanceof Tag t && Objects.equals(id, t.id); }
        @Override public int hashCode() { return 7; }
    }

    public static class Holder {
        public Set<Tag> tags;
        public Set<List<String>> words;
        public Set<Object> anything;
    }

    private static String tags(int count) {
        return IntStream.range(0, count).mapToObj(i -> "{\"id\":\"t" + i + "\"}").collect(Collectors.joining(",", "[", "]"));
    }

    /** Lists of {@code length} strings, each "Aa" or "BB": all have the same hash code. */
    private static String collidingLists(int length) {
        return IntStream.range(0, 1 << length).mapToObj(n -> IntStream.range(0, length)
                .mapToObj(bit -> (n >> bit & 1) == 0 ? "\"Aa\"" : "\"BB\"")
                .collect(Collectors.joining(",", "[", "]"))).collect(Collectors.joining(",", "[", "]"));
    }

    @Test
    void aSetOfManyElementsWithOneHashCodeIsRefused() {
        String tags = "{\"tags\":" + tags(5_000) + "}";
        String words = "{\"words\":" + collidingLists(12) + "}";
        String anything = "{\"anything\":" + collidingLists(12) + "}";
        assertThrows(JsonbException.class, () -> jsonb.fromJson(tags, Holder.class));
        assertThrows(JsonbException.class, () -> jsonb.fromJson(words, Holder.class));
        assertThrows(JsonbException.class, () -> jsonb.fromJson(anything, Holder.class));
    }

    @Test
    void theCostOfASetIsNotTheSquareOfItsSize() {
        String json = "{\"tags\":" + tags(20_000) + "}";
        assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertThrows(JsonbException.class, () -> jsonb.fromJson(json, Holder.class)));
    }

    @Test
    void aSetWithAFewCollisionsIsStillRead() {
        Holder read = jsonb.fromJson("{\"tags\":" + tags(200) + ",\"words\":" + collidingLists(7) + "}", Holder.class);
        assertEquals(200, read.tags.size());
        assertEquals(128, read.words.size());
    }

    @Test
    void aLargeSetOfElementsWithDistinctHashCodesIsStillRead() {
        String json = IntStream.range(0, 20_000).mapToObj(i -> "[\"w" + i + "\"]")
                .collect(Collectors.joining(",", "{\"words\":[", "]}"));
        assertEquals(20_000, jsonb.fromJson(json, Holder.class).words.size());
    }
}
