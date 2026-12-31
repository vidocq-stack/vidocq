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

import java.util.Map;
import java.util.Objects;

/**
 * The definition of a resource an application declares: its type, its absolute java: name, where the definition
 * comes from, the settings (the member names of the definition, untranslated) and the properties. The maps are
 * copied and immutable; {@link #toString()} never writes a value.
 *
 * @param type       the resource type ( {@code datasource}, {@code pool}, ...), not blank
 * @param name       the absolute java: name of the resource
 * @param origin     where the definition comes from (an annotation, a file, ...)
 * @param settings   the member names of the definition, untranslated
 * @param properties the properties of the resource
 */
public record ResourceDefinition(String type, String name, String origin, Map<String, String> settings,
        Map<String, String> properties) {

    public ResourceDefinition {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("type must not be blank");
        }
        Objects.requireNonNull(name, "name");
        if (!name.startsWith("java:")) {
            throw new IllegalArgumentException("name must be an absolute java: name: " + name);
        }
        settings = Map.copyOf(settings);
        properties = Map.copyOf(properties);
    }

    @Override
    public String toString() {
        return "ResourceDefinition[" + type + " " + name + " from " + origin + "]";
    }
}
