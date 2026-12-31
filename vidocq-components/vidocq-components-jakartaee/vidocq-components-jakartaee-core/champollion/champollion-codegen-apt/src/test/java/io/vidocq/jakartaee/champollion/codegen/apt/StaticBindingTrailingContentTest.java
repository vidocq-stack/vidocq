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
package io.vidocq.jakartaee.champollion.codegen.apt;

import jakarta.json.bind.JsonbException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261223-71: {@code fromJson} of a {@code @JsonbStatic} record refuses, with a {@code JsonbException}, content
 * after the record; the generated reader read the record and the rest was ignored.
 */
@DisplayName("JSON-B codegen — fromJson refuses content after a statically bound value (BUG-20261223-71)")
class StaticBindingTrailingContentTest {

    private static final String QUOTE = "{\"postalCode\":\"80331\",\"weightGrams\":1800,\"maxDeliveryDays\":2}";

    @TempDir
    static Path tmp;

    private static GeneratedBindings bindings;
    private static jakarta.json.bind.Jsonb jsonb;
    private static Class<?> rec;

    @BeforeAll
    static void compile() throws Exception {
        bindings = GeneratedBindings.compile(tmp, Map.of("trailing.QuoteInput", """
                package trailing;
                @io.vidocq.jakartaee.champollion.jsonb.spi.JsonbStatic
                public record QuoteInput(String postalCode, int weightGrams, int maxDeliveryDays) {}
                """));
        jsonb = bindings.jsonbWithBindings();
        rec = bindings.type("trailing.QuoteInput");
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
        bindings.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"}", "x", "{}", "1", " ]"})
    void contentAfterTheRecordIsRefused(String trailing) {
        String json = QUOTE + trailing;
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, rec));
        var stream = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        assertThrows(JsonbException.class, () -> jsonb.fromJson(stream, rec));
    }

    @Test
    void theRecordFollowedByWhitespaceIsStillRead() throws Exception {
        assertTrue(bindings.hasBinding("trailing.QuoteInput"));
        Object value = jsonb.fromJson(QUOTE + " \n", rec);
        assertEquals(1800, rec.getMethod("weightGrams").invoke(value));
    }
}
