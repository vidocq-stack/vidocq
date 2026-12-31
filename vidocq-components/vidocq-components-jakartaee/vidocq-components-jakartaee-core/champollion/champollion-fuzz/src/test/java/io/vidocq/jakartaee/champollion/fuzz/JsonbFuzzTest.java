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
package io.vidocq.jakartaee.champollion.fuzz;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.StringReader;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import jakarta.json.JsonException;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * Deserialization, on one {@link Jsonb} as an application keeps one. The first byte of an input chooses the type. A
 * document is refused with a {@link JsonbException} or, if it is not JSON, a {@link JsonException}.
 */
class JsonbFuzzTest {

    private static final Jsonb JSONB = JsonbBuilder.create();

    private static final Type[] TYPES = {
        Shapes.Scalars.class, Shapes.Times.class, Shapes.Tree.class, Shapes.Bag.class, Object.class, listOf(Object.class)
    };

    @FuzzTest(maxDuration = "1m")
    void fromJson(byte[] input) {
        if (input.length == 0) {
            return;
        }
        var type = TYPES[Math.floorMod(input[0], TYPES.length)];
        var text = new String(Arrays.copyOfRange(input, 1, input.length), StandardCharsets.UTF_8);
        assertEquals(
                outcome(() -> JSONB.fromJson(text, type)),
                outcome(() -> JSONB.fromJson(new StringReader(text), type)),
                "a String and a Reader of the same text bind differently");
        var bytes = Arrays.copyOfRange(input, 1, input.length);
        assertEquals(
                outcome(() -> JSONB.fromJson(new ChunkedInputStream(bytes, Integer.MAX_VALUE), type)),
                outcome(() -> JSONB.fromJson(new ChunkedInputStream(bytes, ChunkedReader.chunkSize(input[0])), type)),
                "the size of the reads changes what is bound");
        // Whatever the document did, the instance still reads the next one.
        assertEquals(
                new Shapes.Tree("after", List.of(), null),
                JSONB.fromJson("{\"name\":\"after\",\"children\":[]}", Shapes.Tree.class));
    }

    /** What was bound, written back to compare it, or the refusal. */
    private static String outcome(Supplier<Object> binding) {
        Object bound;
        try {
            bound = binding.get();
        } catch (JsonbException | JsonException _) {
            // a text that is not JSON is refused by the parser, with its own exception
            return "refused";
        }
        try {
            return "bound " + (bound == null ? null : JSONB.toJson(bound));
        } catch (NumberFormatException e) {
            if (!String.valueOf(e.getMessage()).contains("NaN or Infinity")) {
                throw e;
            }
            // 1e999999 binds to an infinite double, which JSON cannot hold: refused when written back
            return "bound, not writable: " + e.getMessage();
        }
    }

    private static Type listOf(Type element) {
        return new ParameterizedType() {
            @Override
            public Type[] getActualTypeArguments() {
                return new Type[] {element};
            }

            @Override
            public Type getRawType() {
                return List.class;
            }

            @Override
            public Type getOwnerType() {
                return null;
            }
        };
    }
}
