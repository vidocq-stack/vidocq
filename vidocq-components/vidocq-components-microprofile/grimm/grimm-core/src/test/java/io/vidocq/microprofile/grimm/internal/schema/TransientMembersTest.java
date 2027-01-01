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

import jakarta.json.bind.annotation.JsonbTransient;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A class is described as the JSON binding writes it: a {@code transient} field, and a property marked
 * {@code @JsonbTransient} on its field or its getter, are not part of the schema.
 */
class TransientMembersTest {

    private final SchemaRegistry registry = new SchemaRegistry();
    private final SchemaGenerator generator = new SchemaGenerator(registry);

    static class Account {
        public String name;
        public transient String cache;
        @JsonbTransient
        public String passwordHash;
        public String token;

        @JsonbTransient
        public String getToken() {
            return token;
        }

        @JsonbTransient
        public String getDerived() {
            return name;
        }

        public String getLabel() {
            return name;
        }
    }

    static class Extended extends Account {
        public String extra;
        public transient String scratch;
    }

    @Test
    void transient_members_and_properties_marked_jsonb_transient_are_not_published() {
        generator.generate(Account.class);

        assertEquals(Set.of("name", "label"), registry.snapshot().get("Account").getProperties().keySet());
    }

    @Test
    void the_members_of_a_superclass_are_read_the_same_way() {
        generator.generate(Extended.class);

        assertEquals(Set.of("name", "label", "extra"), registry.snapshot().get("Extended").getProperties().keySet());
    }
}
