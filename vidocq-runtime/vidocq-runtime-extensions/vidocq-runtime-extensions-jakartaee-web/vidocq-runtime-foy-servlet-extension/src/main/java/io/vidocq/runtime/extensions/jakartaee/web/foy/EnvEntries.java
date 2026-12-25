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
package io.vidocq.runtime.extensions.jakartaee.web.foy;

import io.vidocq.foy.internal.webxml.WebAppDescriptor.EnvEntryDef;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

/**
 * The environment entries a deployment declared in its descriptor, by container. The deployment listener
 * fills this registry once the application is deployed; the {@link EnvEntriesProvider} bean answers the
 * {@code java:comp/env} lookups from it. A container is keyed by its bean manager, compared by identity and
 * held weakly: a stopped container's entries go away with it.
 */
final class EnvEntries {

    private static final Map<Object, Map<String, Object>> BY_CONTAINER =
            Collections.synchronizedMap(new WeakHashMap<>());

    private EnvEntries() {
    }

    static void register(Object container, List<EnvEntryDef> entries) {
        if (entries.isEmpty()) {
            return;
        }
        Map<String, Object> values = new HashMap<>();
        for (EnvEntryDef entry : entries) {
            values.put(entry.name(), convert(entry));
        }
        BY_CONTAINER.put(container, Map.copyOf(values));
    }

    static Optional<Object> lookup(Object container, String name) {
        Map<String, Object> values = BY_CONTAINER.get(container);
        return values == null ? Optional.empty() : Optional.ofNullable(values.get(name));
    }

    /**
     * The value an entry binds, converted to its declared type.
     *
     * @throws IllegalArgumentException when the value does not parse as the declared type, or the type is not
     *                                  one of the environment entry types
     */
    static Object convert(EnvEntryDef entry) {
        String type = entry.type();
        String value = entry.value();
        try {
            return switch (type) {
                case "java.lang.String" -> value;
                case "java.lang.Boolean", "boolean" -> bool(entry);
                case "java.lang.Byte", "byte" -> Byte.valueOf(value);
                case "java.lang.Short", "short" -> Short.valueOf(value);
                case "java.lang.Integer", "int" -> Integer.valueOf(value);
                case "java.lang.Long", "long" -> Long.valueOf(value);
                case "java.lang.Float", "float" -> Float.valueOf(value);
                case "java.lang.Double", "double" -> Double.valueOf(value);
                case "java.lang.Character", "char" -> character(entry);
                default -> throw new IllegalArgumentException(
                        "env-entry " + entry.name() + " has an unsupported type: " + type);
            };
        } catch (NumberFormatException bad) {
            throw new IllegalArgumentException(
                    "env-entry " + entry.name() + " has no " + type + " value: \"" + value + "\"", bad);
        }
    }

    private static Boolean bool(EnvEntryDef entry) {
        if ("true".equalsIgnoreCase(entry.value())) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(entry.value())) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException(
                "env-entry " + entry.name() + " has no boolean value: \"" + entry.value() + "\"");
    }

    private static Character character(EnvEntryDef entry) {
        String value = entry.value();
        if (value.length() != 1) {
            throw new IllegalArgumentException(
                    "env-entry " + entry.name() + " has no character value: \"" + value + "\"");
        }
        return value.charAt(0);
    }
}
