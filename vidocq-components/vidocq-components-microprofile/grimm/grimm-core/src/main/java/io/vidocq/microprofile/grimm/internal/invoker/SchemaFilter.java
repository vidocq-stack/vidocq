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
package io.vidocq.microprofile.grimm.internal.invoker;

import org.eclipse.microprofile.openapi.OASFilter;
import org.eclipse.microprofile.openapi.models.media.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Hands a schema, and the schemas nested in it, to {@link OASFilter#filterSchema(Schema)}, the nested ones first, as
 * the leaves of the model are. A nested schema the filter returns {@code null} for is removed from its parent.
 */
final class SchemaFilter {

    private final OASFilter filter;
    /** The schemas being walked: a model built by code may hold one twice, or itself. */
    private final Set<Schema> walking = Collections.newSetFromMap(new IdentityHashMap<>());

    SchemaFilter(OASFilter filter) {
        this.filter = filter;
    }

    /** The schema the filter makes of {@code schema}, {@code null} when it removes it. */
    Schema apply(Schema schema) {
        if (schema == null) {
            return null;
        }
        if (!walking.add(schema)) {
            return schema; // already being walked: a cycle
        }
        try {
            nested(schema);
        } finally {
            walking.remove(schema);
        }
        return filter.filterSchema(schema);
    }

    private void nested(Schema schema) {
        map(schema.getProperties(), schema::setProperties);
        map(schema.getPatternProperties(), schema::setPatternProperties);
        map(schema.getDependentSchemas(), schema::setDependentSchemas);
        list(schema.getAllOf(), schema::setAllOf);
        list(schema.getAnyOf(), schema::setAnyOf);
        list(schema.getOneOf(), schema::setOneOf);
        list(schema.getPrefixItems(), schema::setPrefixItems);
        single(schema.getItems(), schema::setItems);
        single(schema.getNot(), schema::setNot);
        single(schema.getAdditionalPropertiesSchema(), schema::setAdditionalPropertiesSchema);
        single(schema.getContains(), schema::setContains);
        single(schema.getPropertyNames(), schema::setPropertyNames);
        single(schema.getUnevaluatedItems(), schema::setUnevaluatedItems);
        single(schema.getUnevaluatedProperties(), schema::setUnevaluatedProperties);
    }

    private void single(Schema child, Consumer<Schema> setter) {
        if (child != null) {
            setter.accept(apply(child));
        }
    }

    private void list(List<Schema> children, Consumer<List<Schema>> setter) {
        if (children == null || children.isEmpty()) return;
        List<Schema> kept = new ArrayList<>();
        for (Schema child : children) {
            Schema filtered = apply(child);
            if (filtered != null) kept.add(filtered);
        }
        setter.accept(kept);
    }

    private void map(Map<String, Schema> children, Consumer<Map<String, Schema>> setter) {
        if (children == null || children.isEmpty()) return;
        Map<String, Schema> kept = new LinkedHashMap<>();
        children.forEach((name, child) -> {
            Schema filtered = apply(child);
            if (filtered != null) kept.put(name, filtered);
        });
        setter.accept(kept);
    }
}
