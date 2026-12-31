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
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbProperty;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The error names what the document lacks: its member, not the Java parameter, {@code arg1} without -parameters. */
@DisplayName("JSON-B — the error of a missing creator parameter names the JSON member (BUG-20261204-97)")
class MissingCreatorParameterTest {

    public static class Sign {
        final String name;
        final Integer year;

        @JsonbCreator
        public Sign(@JsonbProperty("name") String name, @JsonbProperty("first-seen") Integer year) {
            this.name = name;
            this.year = year;
        }
    }

    @Test
    void theJsonNameIsInTheMessage() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withCreatorParametersRequired(true))) {
            var e = assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"name\":\"ankh\"}", Sign.class));
            assertEquals("Missing required @JsonbCreator parameter 'first-seen' for " + Sign.class.getName(),
                    e.getMessage());
        }
    }
}
