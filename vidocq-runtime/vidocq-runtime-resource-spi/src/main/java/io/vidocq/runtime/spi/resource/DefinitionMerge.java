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

import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Merges resource definitions: one definition per name, sorted by name. Equal definitions count once; two
 * different ones under one name are rejected. A declared definition replaces an annotated one of the same name.
 */
final class DefinitionMerge {

    private DefinitionMerge() {
    }

    static List<ResourceDefinition> distinct(Collection<ResourceDefinition> definitions) {
        Map<String, ResourceDefinition> byName = new LinkedHashMap<>();
        for (ResourceDefinition definition : definitions) {
            ResourceDefinition existing = byName.get(definition.name());
            if (existing == null) {
                byName.put(definition.name(), definition);
            } else if (!existing.equals(definition)) {
                throw new IllegalStateException("Two different definitions of " + definition.name() + ": "
                        + existing + " and " + definition);
            }
        }
        return byName.values().stream()
                .sorted(Comparator.comparing(ResourceDefinition::name))
                .toList();
    }

    static List<ResourceDefinition> merge(Collection<ResourceDefinition> annotated,
            Collection<ResourceDefinition> declared) {
        Map<String, ResourceDefinition> byName = new LinkedHashMap<>();
        for (ResourceDefinition definition : distinct(annotated)) {
            byName.put(definition.name(), definition);
        }
        for (ResourceDefinition definition : distinct(declared)) {
            byName.put(definition.name(), definition);
        }
        return byName.values().stream()
                .sorted(Comparator.comparing(ResourceDefinition::name))
                .toList();
    }
}
