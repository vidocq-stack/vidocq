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
package io.vidocq.microprofile.ravel.internal;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A value with a {@code ${} that is never closed fails naming its key, never quoting the value, which may be a secret. */
class UnterminatedExpressionTest {

    private static final String SECRET = "p4ss${w0rd";

    private static RavelConfig config(Map<String, String> entries) {
        return new RavelConfig(List.of(MapConfigSource.of("test", 100, entries)), BuiltInConverters.all(),
                UnterminatedExpressionTest.class.getClassLoader());
    }

    @Test
    void the_message_names_the_key_and_not_the_value() {
        RavelConfig config = config(Map.of("db.password", SECRET));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> config.getValue("db.password", String.class));

        assertEquals("Unterminated property expression in the value of 'db.password'", failure.getMessage());
        assertFalse(String.valueOf(failure).contains("w0rd"), failure::toString);
    }

    @Test
    void a_nested_key_or_default_part_is_named_by_its_key_too() {
        RavelConfig config = config(Map.of("a", "${b:${c}", "b", "${", "outer", "x-${inner:p4ss${"));

        for (String key : List.of("a", "b", "outer")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> config.getValue(key, String.class), key);
            assertEquals("Unterminated property expression in the value of '" + key + "'", failure.getMessage());
        }
    }

    @Test
    void the_key_of_a_value_reached_through_a_reference_is_the_one_named() {
        RavelConfig config = config(Map.of("front", "${back}", "back", "s3cr3t${"));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> config.getValue("front", String.class));

        assertEquals("Unterminated property expression in the value of 'back'", failure.getMessage());
    }
}
