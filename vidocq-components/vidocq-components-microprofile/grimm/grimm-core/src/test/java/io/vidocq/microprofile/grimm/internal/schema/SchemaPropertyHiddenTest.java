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
package io.vidocq.microprofile.grimm.internal.schema;

import jakarta.validation.constraints.NotNull;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.media.SchemaProperty;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code @SchemaProperty(hidden = true)} removes the property even when it is the last one, or the last required one. */
class SchemaPropertyHiddenTest {

    private final SchemaRegistry registry = new SchemaRegistry();
    private final SchemaGenerator generator = new SchemaGenerator(registry);

    @Schema(properties = @SchemaProperty(name = "secret", hidden = true))
    static class OnlyProperty {
        public String secret;
    }

    @Schema(properties = @SchemaProperty(name = "secret", hidden = true))
    static class OnlyRequired {
        @NotNull
        public String secret;
        public String other;
    }

    @Schema(properties = @SchemaProperty(name = "secret", hidden = true))
    static class RequiredRemains {
        @NotNull
        public String secret;
        @NotNull
        public String other;
    }

    @Test
    void the_last_property_of_a_schema_can_be_hidden() {
        generator.generate(OnlyProperty.class);

        assertNull(registry.snapshot().get("OnlyProperty").getProperties());
    }

    @Test
    void a_hidden_property_leaves_the_required_list_even_when_others_remain() {
        generator.generate(OnlyRequired.class);

        var body = registry.snapshot().get("OnlyRequired");
        assertEquals(Set.of("other"), body.getProperties().keySet());
        assertNull(body.getRequired(), String.valueOf((List<String>) body.getRequired()));
    }

    @Test
    void the_other_required_properties_stay_required_when_one_is_hidden() {
        generator.generate(RequiredRemains.class);

        var body = registry.snapshot().get("RequiredRemains");
        assertEquals(Set.of("other"), body.getProperties().keySet());
        assertEquals(List.of("other"), body.getRequired());
    }
}
