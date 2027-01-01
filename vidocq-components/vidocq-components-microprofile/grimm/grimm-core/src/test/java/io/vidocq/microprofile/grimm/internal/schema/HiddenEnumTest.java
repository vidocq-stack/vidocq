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

import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.eclipse.microprofile.openapi.models.media.Schema.SchemaType.STRING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Schema(hidden = true)} on an enum: neither the enum nor its constants are published. */
class HiddenEnumTest {

    private final SchemaRegistry registry = new SchemaRegistry();
    private final SchemaGenerator generator = new SchemaGenerator(registry);

    @Schema(hidden = true)
    enum Internal { ALPHA, BETA }

    @Test
    void a_hidden_enum_gives_a_plain_string_and_registers_nothing() {
        var schema = generator.generate(Internal.class);

        assertNull(schema.getRef());
        assertNull(schema.getEnumeration());
        assertEquals(List.of(STRING), schema.getType());
        assertTrue(registry.snapshot().isEmpty(), registry.snapshot()::toString);
    }
}
