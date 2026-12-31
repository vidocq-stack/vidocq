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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

import io.vidocq.runtime.spi.resource.ResourceDefinition;
import io.vidocq.runtime.spi.resource.ResourceDeclarations;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The pools the application itself declares: its {@code @DataSourceDefinition}s, which
 * {@code vidocq-runtime-mansart-pool-datasources-codegen} writes in each module it compiles, so that the start reads no
 * annotation, and what other extensions declare ({@link ResourceDeclarations}).
 */
final class DefinedDataSources {

    private DefinedDataSources() {
    }

    /** By pool name; a descriptor's data source replaces the annotation's one of the same pool, even under another name. */
    static Map<String, PoolDefinition> byPool(List<ResourceDefinition> definitions) {
        Map<String, PoolDefinition> annotated = new TreeMap<>();
        Map<String, PoolDefinition> declared = new TreeMap<>();
        for (ResourceDefinition definition : definitions) {
            add(poolOf(definition), definition.origin().equals(PoolDefinition.ANNOTATION) ? annotated : declared);
        }
        annotated.putAll(declared);
        return annotated;
    }

    /** The definition as the pool knows it: a size or a time that is not a number names its definition and asks for a build. */
    private static PoolDefinition poolOf(ResourceDefinition definition) {
        try {
            return PoolDefinition.of(definition.origin(), definition.name(), definition.settings(),
                    definition.properties());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("The " + definition.origin() + " " + definition.name()
                    + " sets a size or a time that is not a number: build the application again", e);
        }
    }

    private static void add(PoolDefinition definition, Map<String, PoolDefinition> byPool) {
        PoolDefinition other = byPool.putIfAbsent(definition.pool(), definition);
        // The same one: a module that is in two layers.
        if (other != null && !other.equals(definition)) {
            throw new IllegalStateException("Two data sources of the application, " + other.written() + " and "
                    + definition.written() + ", are different and both the pool " + definition.pool()
                    + ": rename or remove one of them");
        }
    }
}
