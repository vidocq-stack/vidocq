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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import jakarta.json.bind.JsonbException;
import jakarta.json.bind.config.PropertyNamingStrategy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * The JSON names a configuration gives the properties no {@code @JsonbProperty} names (JSON-B 3.0 §4.1.3): those of a
 * predefined strategy, or of the {@link PropertyNamingStrategy} of the application. The names are computed once, when
 * the writer or the reader of a class is built.
 */
final class PropertyNames {

    /** The default mapping: the JSON name of a property is its Java name. */
    static final PropertyNames UNCHANGED = new PropertyNames(UnaryOperator.identity());

    private static final List<String> PREDEFINED = List.of(PropertyNamingStrategy.IDENTITY,
            PropertyNamingStrategy.LOWER_CASE_WITH_DASHES, PropertyNamingStrategy.LOWER_CASE_WITH_UNDERSCORES,
            PropertyNamingStrategy.UPPER_CAMEL_CASE, PropertyNamingStrategy.UPPER_CAMEL_CASE_WITH_SPACES,
            PropertyNamingStrategy.CASE_INSENSITIVE);

    private final UnaryOperator<String> strategy;
    private final boolean ignoringCase;

    private PropertyNames(UnaryOperator<String> strategy) {
        this(strategy, false);
    }

    private PropertyNames(UnaryOperator<String> strategy, boolean ignoringCase) {
        this.strategy = strategy;
        this.ignoringCase = ignoringCase;
    }

    /**
     * The names under {@code configured}, the value of {@code JsonbConfig.PROPERTY_NAMING_STRATEGY}, or {@code null}.
     *
     * @throws JsonbException when it is neither a {@link PropertyNamingStrategy} nor the name of a predefined one
     */
    static PropertyNames of(Object configured) {
        return switch (configured) {
            case PropertyNamingStrategy custom -> new PropertyNames(custom::translateName);
            case String name -> predefined(name);
            case null -> UNCHANGED;
            default -> throw unknown(configured);
        };
    }

    private static PropertyNames predefined(String strategy) {
        return switch (strategy) {
            case PropertyNamingStrategy.IDENTITY -> UNCHANGED;
            case PropertyNamingStrategy.LOWER_CASE_WITH_DASHES -> new PropertyNames(name -> lowerCaseWith(name, '-'));
            case PropertyNamingStrategy.LOWER_CASE_WITH_UNDERSCORES -> new PropertyNames(name -> lowerCaseWith(name, '_'));
            case PropertyNamingStrategy.UPPER_CAMEL_CASE -> new PropertyNames(PropertyNames::upperCamelCase);
            case PropertyNamingStrategy.UPPER_CAMEL_CASE_WITH_SPACES ->
                    new PropertyNames(name -> withSpaces(upperCamelCase(name)));
            case PropertyNamingStrategy.CASE_INSENSITIVE -> new PropertyNames(UnaryOperator.identity(), true);
            default -> throw unknown(strategy);
        };
    }

    private static JsonbException unknown(Object configured) {
        return new JsonbException("Unknown property naming strategy '" + configured + "': expected a "
                + PropertyNamingStrategy.class.getName() + ", or one of " + PREDEFINED);
    }

    /** The JSON name of the property {@code propertyName}, which no annotation names. */
    String jsonName(String propertyName) {
        return strategy.apply(propertyName);
    }

    /**
     * The map a reader looks the members of a document up in, from the members of a type by JSON name:
     * {@code byName} itself, but under {@link PropertyNamingStrategy#CASE_INSENSITIVE}, where a name that is not there
     * finds the member whose name differs by its case only.
     */
    <V> Map<String, V> lookup(Map<String, V> byName) {
        if (!ignoringCase) return byName;
        Map<String, V> anyCase = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        byName.forEach(anyCase::putIfAbsent);
        return new HashMap<>(byName) {
            @Override
            public V get(Object name) {
                V exact = super.get(name);
                return exact != null ? exact : anyCase.get(name);
            }
        };
    }

    private static String upperCamelCase(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static String lowerCaseWith(String name, char delimiter) {
        var sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c) && i > 0) sb.append(delimiter);
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static String withSpaces(String name) {
        var sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c) && i > 0) sb.append(' ');
            sb.append(c);
        }
        return sb.toString();
    }
}
