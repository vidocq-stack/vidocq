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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DefinitionMergeTest {

    private static ResourceDefinition of(String name, String origin, String url) {
        return new ResourceDefinition("datasource", name, origin, Map.of("url", url), Map.of());
    }

    @Test
    void equalDefinitionsCountOnce() {
        assertEquals(1, DefinitionMerge.distinct(List.of(of("java:app/a", "@X", "u"), of("java:app/a", "@X", "u"))).size());
    }

    @Test
    void twoDifferentDefinitionsOfOneNameFail() {
        List<ResourceDefinition> definitions = List.of(
                of("java:app/a", "@X", "s3cret"), of("java:app/a", "@Y", "other"));
        var failure = assertThrows(IllegalStateException.class, () -> DefinitionMerge.distinct(definitions));
        assertTrue(failure.getMessage().contains("java:app/a"));
        assertTrue(failure.getMessage().contains("@X") && failure.getMessage().contains("@Y"));
        assertFalse(failure.getMessage().contains("s3cret"));
    }

    @Test
    void aDeclaredDefinitionReplacesTheAnnotatedOne() {
        var merged = DefinitionMerge.merge(
                List.of(of("java:app/b", "@X", "kept"), of("java:app/a", "@X", "old")),
                List.of(of("java:app/a", "<data-source>", "new")));
        assertEquals(List.of("new", "kept"), merged.stream().map(d -> d.settings().get("url")).toList());
    }

    @Test
    void twoDifferentDeclaredDefinitionsFail() {
        List<ResourceDefinition> annotated = List.of();
        List<ResourceDefinition> declared = List.of(
                of("java:app/a", "<data-source>", "1"), of("java:app/a", "<data-source>", "2"));
        assertThrows(IllegalStateException.class, () -> DefinitionMerge.merge(annotated, declared));
    }
}
