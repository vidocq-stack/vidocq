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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** JSON-B 3.0 §4.1.3 lists the strategy names: another one would silently leave every name as it is. */
@DisplayName("JSON-B — an unknown naming strategy is refused (BUG-20261204-95)")
class UnknownNamingStrategyTest {

    public record Sign(String firstSeenYear) {}

    @Test
    void anUnknownNameIsRefusedWhenTheJsonbIsCreated() {
        var config = new JsonbConfig().withPropertyNamingStrategy("LOWER_CASE_WITH_DOTS");
        var e = assertThrows(JsonbException.class, () -> JsonbBuilder.create(config));
        assertTrue(e.getMessage().contains("LOWER_CASE_WITH_DOTS"), e.getMessage());
        assertTrue(e.getMessage().contains("LOWER_CASE_WITH_DASHES"), "the known names: " + e.getMessage());
    }

    @Test
    void aValueThatIsNoStrategyIsRefused() {
        var config = new JsonbConfig().setProperty(JsonbConfig.PROPERTY_NAMING_STRATEGY, 7);
        assertThrows(JsonbException.class, () -> JsonbBuilder.create(config));
    }

    @Test
    void identityIsTheDefault() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withPropertyNamingStrategy("IDENTITY"))) {
            assertEquals("{\"firstSeenYear\":\"1822\"}", jsonb.toJson(new Sign("1822")));
        }
    }
}
