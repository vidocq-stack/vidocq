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
package io.vidocq.runtime.spi.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ResourceDefinitionTest {

    private static ResourceDefinition of(String type, String name, Map<String, String> settings) {
        return new ResourceDefinition(type, name, "@X", settings, Map.of());
    }

    @Test
    void copiesItsMaps() {
        Map<String, String> settings = new HashMap<>(Map.of("url", "u"));
        ResourceDefinition definition = of("datasource", "java:app/a", settings);
        settings.put("url", "changed");
        assertEquals("u", definition.settings().get("url"));
        Map<String, String> properties = definition.properties();
        assertThrows(UnsupportedOperationException.class, () -> properties.put("a", "b"));
    }

    @Test
    void refusesARelativeNameAndABlankType() {
        Map<String, String> noSettings = Map.of();
        assertThrows(IllegalArgumentException.class, () -> of("datasource", "jdbc/a", noSettings));
        assertThrows(IllegalArgumentException.class, () -> of(" ", "java:app/a", noSettings));
        assertThrows(NullPointerException.class, () -> of("datasource", null, noSettings));
    }

    @Test
    void neverWritesAValue() {
        ResourceDefinition definition = new ResourceDefinition("datasource", "java:app/a", "@X",
                Map.of("password", "s3cret"), Map.of("token", "t0ken"));
        assertEquals("ResourceDefinition[datasource java:app/a from @X]", definition.toString());
    }
}
