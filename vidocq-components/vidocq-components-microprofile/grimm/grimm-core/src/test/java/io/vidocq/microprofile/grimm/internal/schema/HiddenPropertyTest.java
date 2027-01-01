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
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A property is hidden as a whole: {@code @Schema(hidden = true)} on its getter, on its field or on an override in a
 * subclass keeps it, and its {@code required} entry, out of the schema, wherever the other declarations of it are.
 */
class HiddenPropertyTest {

    private final SchemaRegistry registry = new SchemaRegistry();
    private final SchemaGenerator generator = new SchemaGenerator(registry);

    static class HiddenGetterWithField {
        @NotNull
        private String role = "admin";
        private String visible = "v";

        @Schema(hidden = true)
        public String getRole() {
            return role;
        }

        public String getVisible() {
            return visible;
        }
    }

    static class Parent {
        private String secret;
        private String name;

        public String getSecret() {
            return secret;
        }

        public String getName() {
            return name;
        }
    }

    static class HidingChild extends Parent {
        @Override
        @Schema(hidden = true)
        public String getSecret() {
            return "x";
        }
    }

    static class HidingParent {
        @Schema(hidden = true)
        public String getSecret() {
            return "x";
        }

        public String getName() {
            return "n";
        }
    }

    static class PlainChild extends HidingParent {
        @Override
        public String getSecret() {
            return "y";
        }
    }

    static class HiddenFieldPlainGetters {
        @Schema(hidden = true)
        private String internal;

        public String getInternal() {
            return internal;
        }
    }

    @Test
    void a_getter_marked_hidden_hides_the_property_a_field_of_the_same_name_declares() {
        generator.generate(HiddenGetterWithField.class);

        var body = registry.snapshot().get("HiddenGetterWithField");
        assertEquals(java.util.Set.of("visible"), body.getProperties().keySet());
        assertTrue(body.getRequired() == null || !body.getRequired().contains("role"), String.valueOf(body.getRequired()));
    }

    @Test
    void a_getter_a_subclass_overrides_as_hidden_stays_hidden_while_the_superclass_is_walked() {
        generator.generate(HidingChild.class);

        var body = registry.snapshot().get("HidingChild");
        assertNotNull(body);
        assertEquals(java.util.Set.of("name"), body.getProperties().keySet());
    }

    @Test
    void a_property_hidden_in_the_superclass_stays_hidden_when_a_subclass_overrides_the_getter_plainly() {
        generator.generate(PlainChild.class);

        var body = registry.snapshot().get("PlainChild");
        assertNotNull(body);
        assertEquals(java.util.Set.of("name"), body.getProperties().keySet());
    }

    @Test
    void a_hidden_field_still_hides_its_plain_getters() {
        generator.generate(HiddenFieldPlainGetters.class);

        var body = registry.snapshot().get("HiddenFieldPlainGetters");
        assertFalse(body.getProperties() != null && body.getProperties().containsKey("internal"));
    }
}
