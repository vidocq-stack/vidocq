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

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code jsonb.fail-on-unknown-properties} applies to every object read, not to beans only. */
@DisplayName("JSON-B — jsonb.fail-on-unknown-properties on records (BUG-20261204-96)")
class UnknownPropertyOfRecordTest {

    public record Plain(String name) {}

    public record Outer(Plain inner) {}

    @JsonbTypeInfo(key = "kind", value = {
            @JsonbSubtype(alias = "bird", type = Bird.class), @JsonbSubtype(alias = "fish", type = Fish.class)})
    public interface Sign {}

    public static class Bird implements Sign {
        public String name;
    }

    public record Fish(String name) implements Sign {}

    private static Jsonb failing(boolean fail) {
        return JsonbBuilder.create(new JsonbConfig().setProperty("jsonb.fail-on-unknown-properties", fail));
    }

    @Test
    void aRecordWithAnUnknownMemberIsRefused() throws Exception {
        try (Jsonb jsonb = failing(true)) {
            var e = assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"name\":\"a\",\"nope\":2}", Plain.class));
            assertTrue(e.getMessage().contains("'nope'") && e.getMessage().contains("Plain"), e.getMessage());
            assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"inner\":{\"nope\":2}}", Outer.class));
            assertEquals(new Plain("a"), jsonb.fromJson("{\"name\":\"a\"}", Plain.class));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"bird", "fish"})
    void soIsAPolymorphicValue(String kind) throws Exception {
        String known = "{\"kind\":\"" + kind + "\",\"name\":\"a\"}";
        String unknown = "{\"kind\":\"" + kind + "\",\"nope\":[1]}";
        try (Jsonb jsonb = failing(true)) {
            assertEquals(known, jsonb.toJson(jsonb.fromJson(known, Sign.class)));
            assertThrows(JsonbException.class, () -> jsonb.fromJson(unknown, Sign.class));
        }
        try (Jsonb jsonb = failing(false)) {
            assertEquals("{\"kind\":\"" + kind + "\"}", jsonb.toJson(jsonb.fromJson(unknown, Sign.class)));
        }
    }
}
