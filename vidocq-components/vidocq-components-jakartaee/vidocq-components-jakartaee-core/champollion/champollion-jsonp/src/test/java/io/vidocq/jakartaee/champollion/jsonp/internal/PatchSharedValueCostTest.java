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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A value that a {@code copy} leaves at two places is one instance: a change of it at one place must not make the
 * nesting check forget the levels of the wide array that still holds it at the other, or each round of such changes
 * walks the whole array again.
 */
class PatchSharedValueCostTest {

    private static JsonObject op(String name, String path, JsonValue value) {
        var op = Json.createObjectBuilder().add("op", name).add("path", path);
        return value == null ? op.build() : op.add("value", value).build();
    }

    private static JsonObject transfer(String name, String from, String path) {
        return Json.createObjectBuilder().add("op", name).add("from", from).add("path", path).build();
    }

    private static JsonArray countedArray(int size, AtomicInteger visits) {
        JsonValue counted = () -> {
            visits.incrementAndGet();
            return JsonValue.ValueType.NULL;
        };
        return ChampollionJsonArray.of(Collections.nCopies(size, counted));
    }

    @Test
    void aWideArrayHoldingACopiedValueIsNotWalkedAgainAtEachRound() {
        var visits = new AtomicInteger();
        JsonObject doc = ChampollionJsonObject.of(Map.of("b", countedArray(5_000, visits),
                "c", JsonValue.EMPTY_JSON_OBJECT));
        JsonArrayBuilder ops = Json.createArrayBuilder();
        int rounds = 100;
        for (int i = 0; i < rounds; i++) {
            ops.add(op("add", "/t", Json.createArrayBuilder().add(0).build()));
            ops.add(transfer("copy", "/t", "/b/0"));
            ops.add(transfer("move", "/b", "/c/b"));
            ops.add(transfer("move", "/c/b", "/b"));
            ops.add(op("replace", "/t/0", Json.createValue(0)));
            ops.add(op("replace", "/b/0/0", Json.createValue(0)));
        }
        var patch = new ChampollionJsonPatch(ops.build());
        visits.set(0);
        JsonObject result = patch.apply(doc);
        assertEquals(5_000 + rounds, result.getJsonArray("b").size());
        // A few walks of the array: 5,000 values each; one per round before.
        assertTrue(visits.get() <= 5 * 5_000, visits.get() + " values visited");
    }
}
