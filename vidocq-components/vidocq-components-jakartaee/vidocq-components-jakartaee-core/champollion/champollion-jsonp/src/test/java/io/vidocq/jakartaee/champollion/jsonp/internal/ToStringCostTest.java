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
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * {@code toString()} of an array or an object writes the text of the whole value into one buffer: a value nested a
 * few hundred levels deep used to build the text of each subtree as a string of its own at every level, and copy it
 * into its parent, so that it allocated its depth times its size.
 */
class ToStringCostTest {

    private static JsonArray numbers(int count) {
        JsonArrayBuilder builder = Json.createArrayBuilder();
        for (int i = 0; i < count; i++) builder.add(10_000 + i);
        return builder.build();
    }

    /** {@code depth} levels of arrays and objects, one in the other, around {@code inner}. */
    private static JsonValue nested(JsonValue inner, int depth) {
        JsonValue value = inner;
        for (int level = 0; level < depth; level++) {
            value = level % 2 == 0 ? Json.createArrayBuilder().add(value).build()
                    : Json.createObjectBuilder().add("k", value).build();
        }
        return value;
    }

    private static long allocatedBy(Runnable call) {
        try {
            Object threads = Class.forName("java.lang.management.ManagementFactory")
                    .getMethod("getThreadMXBean").invoke(null);
            Method allocated = Class.forName("com.sun.management.ThreadMXBean")
                    .getMethod("getCurrentThreadAllocatedBytes");
            call.run();
            long before = (Long) allocated.invoke(threads);
            call.run();
            return (Long) allocated.invoke(threads) - before;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("com.sun.management.ThreadMXBean is not available", e);
        }
    }

    @Test
    void theTextOfADeepValueIsWrittenOnceIntoOneBuffer() {
        JsonValue value = nested(numbers(20_000), 400);
        int length = value.toString().length();
        assertTrue(length > 100_000, "length " + length);
        long bytes = allocatedBy(value::toString);
        // The buffer grows by doubling and is copied into the string: a few times the text, not 400 times.
        assertTrue(bytes < 16L * length, bytes + " bytes allocated for " + length + " characters");
    }

    @Test
    void theTextIsTheSameAsBefore() {
        JsonObject object = Json.createObjectBuilder()
                .add("a", Json.createArrayBuilder().add(1).add("x\"y").addNull().add(true)
                        .add(Json.createObjectBuilder().add("b", 1.5).build()))
                .add("c", Json.createObjectBuilder().build())
                .add("d", Json.createArrayBuilder().build())
                .build();
        assertEquals("{\"a\":[1,\"x\\\"y\",null,true,{\"b\":1.5}],\"c\":{},\"d\":[]}", object.toString());
    }
}
