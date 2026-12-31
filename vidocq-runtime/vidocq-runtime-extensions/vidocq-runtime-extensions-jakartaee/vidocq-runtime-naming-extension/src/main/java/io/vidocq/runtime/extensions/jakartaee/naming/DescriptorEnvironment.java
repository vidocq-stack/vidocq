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
package io.vidocq.runtime.extensions.jakartaee.naming;

import io.vidocq.jakartaee.vauban.naming.JndiName;

import javax.naming.InvalidNameException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * What the environment elements of {@code web.xml} and of the web fragments say, as names of the {@code java:}
 * namespaces. It names no type of Foy, which an application without servlets does not have.
 *
 * @param values     the value of each {@code <env-entry>} that has one, by name
 * @param links      the {@code <lookup-name>} of each reference that has one, by name
 * @param pools      the name under {@code java:comp/env} of the pool of each {@code <data-source>} named elsewhere, by
 *                   that name: a link as {@link BuiltLinks} has, which the pool answers
 * @param references every element that declares a name, for the check at start
 * @param callbacks  the {@code <post-construct>} and {@code <pre-destroy>} methods, which nothing runs
 */
record DescriptorEnvironment(Map<String, Object> values, Map<String, String> links, Map<String, String> pools,
                             List<Reference> references, List<Reference> callbacks) {

    private static final String ENTRY = "env-entry";
    /** The element whose resource is a pool. */
    static final String DATA_SOURCE = "data-source";
    private static final String ENVIRONMENT = "java:comp/env/";
    /** Where else a data source may be; what follows is the name of its pool. */
    private static final List<String> NAMESPACES = List.of("java:module/", "java:app/", "java:global/");

    /** The elements whose {@code <lookup-name>} is answered. */
    private static final Set<String> LINKED = Set.of(ENTRY, "resource-ref", "resource-env-ref",
            "message-destination-ref");
    private static final Set<String> LIFECYCLE = Set.of("post-construct", "pre-destroy");
    /** Those the persistence provider reads, and the one that names a destination within the descriptors only. */
    private static final Set<String> LEFT_OUT = Set.of("persistence-unit-ref", "persistence-context-ref",
            "message-destination");

    static final DescriptorEnvironment EMPTY =
            new DescriptorEnvironment(Map.of(), Map.of(), Map.of(), List.of(), List.of());

    /**
     * An element and what it names.
     *
     * @param element the element, such as {@code resource-ref}
     * @param name    the absolute name, such as {@code java:comp/env/jdbc/orders}; for a callback, its method
     */
    record Reference(String element, String name) {
    }

    /**
     * An element as the descriptors write it.
     *
     * @param element    the element, such as {@code env-entry}
     * @param name       its name, relative to {@code java:comp/env} unless it starts with {@code java:}
     * @param type       its {@code <env-entry-type>}, or {@code null}
     * @param value      its {@code <env-entry-value>} with its spaces, or {@code null}
     * @param lookupName its {@code <lookup-name>}, or {@code null}
     */
    record Declared(String element, String name, String type, String value, String lookupName) {
        /** The same declaration as another element. */
        Declared as(String other) {
            return new Declared(other, name, type, value, lookupName);
        }
    }

    /**
     * Reads what the elements say.
     *
     * @param loader the class loader of the application, for the entries of type {@code Class} or an enum
     * @throws IllegalStateException when a name is no JNDI name, an entry has a value its type does not have, or the
     *                               links loop. The message never quotes a value, which may be a password.
     */
    static DescriptorEnvironment of(List<Declared> elements, ClassLoader loader) {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, String> links = new LinkedHashMap<>();
        Map<String, String> pools = new LinkedHashMap<>();
        List<Reference> references = new ArrayList<>();
        List<Reference> callbacks = new ArrayList<>();
        for (Declared declared : elements) {
            if (LIFECYCLE.contains(declared.element())) {
                callbacks.add(new Reference(declared.element(), declared.name()));
            } else if (!LEFT_OUT.contains(declared.element())) {
                String name = absolute(declared);
                references.add(new Reference(declared.element(), name));
                if (declared.element().equals(ENTRY) && declared.value() != null) {
                    values.put(name, value(declared, loader));
                } else if (LINKED.contains(declared.element()) && declared.lookupName() != null) {
                    links.put(name, declared.lookupName());
                } else if (declared.element().equals(DATA_SOURCE)) {
                    NAMESPACES.stream().filter(name::startsWith)
                            .forEach(space -> pools.put(name, ENVIRONMENT + name.substring(space.length())));
                }
            }
        }
        links.keySet().forEach(name -> refuseLoop(name, links));
        return new DescriptorEnvironment(values, links, pools, List.copyOf(references), List.copyOf(callbacks));
    }

    private static String absolute(Declared declared) {
        String name = declared.name().startsWith("java:") ? declared.name() : ENVIRONMENT + declared.name();
        try {
            return JndiName.parse(name).toString();
        } catch (InvalidNameException invalid) {
            throw new IllegalStateException(written(declared) + " has a name that cannot be looked up: "
                    + invalid.getMessage(), invalid);
        }
    }

    private static void refuseLoop(String name, Map<String, String> links) {
        Set<String> chain = new LinkedHashSet<>();
        for (String current = name; current != null; current = links.get(current)) {
            if (!chain.add(current)) {
                throw new IllegalStateException("The <lookup-name>s of the descriptors loop: "
                        + String.join(" -> ", chain) + " -> " + current);
            }
        }
    }

    private static Object value(Declared entry, ClassLoader loader) {
        String type = entry.type();
        if (type == null || type.isEmpty()) {
            throw new IllegalStateException(written(entry) + " has a value but no <env-entry-type>");
        }
        String raw = entry.value();
        String text = raw.strip();
        try {
            return switch (type) {
                case "java.lang.String" -> raw;
                case "java.lang.Character" -> character(raw);
                case "java.lang.Byte" -> Byte.valueOf(text);
                case "java.lang.Short" -> Short.valueOf(text);
                case "java.lang.Integer" -> Integer.valueOf(text);
                case "java.lang.Long" -> Long.valueOf(text);
                case "java.lang.Float" -> Float.valueOf(text);
                case "java.lang.Double" -> Double.valueOf(text);
                case "java.lang.Boolean" -> Boolean.valueOf(text);
                case "java.lang.Class" -> loader.loadClass(text);
                default -> constant(loader.loadClass(type), text);
            };
        } catch (IllegalArgumentException | ClassNotFoundException _) {
            // Without the cause: its message quotes the value, which may be a password.
            throw new IllegalStateException(written(entry) + " has a value that is no " + type + ": an entry is a "
                    + "String, a Character, a number, a Boolean, a Class or a constant of an enum the application has");
        }
    }

    private static Character character(String raw) {
        String text = raw.length() == 1 ? raw : raw.strip();
        if (text.length() != 1) {
            throw new IllegalArgumentException("not one character");
        }
        return text.charAt(0);
    }

    /** The constant of an enum; {@code getEnumConstants} answers {@code null} for any other type. */
    private static Object constant(Class<?> type, String name) {
        Object[] constants = type.getEnumConstants();
        return Stream.of(constants == null ? new Object[0] : constants)
                .filter(constant -> ((Enum<?>) constant).name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no such constant"));
    }

    private static String written(Declared declared) {
        return "The <" + declared.element() + "> '" + declared.name() + "' of the descriptors";
    }

    /** Whether the descriptors give this name a value or a link. */
    boolean answers(String name) {
        return values.containsKey(name) || links.containsKey(name);
    }
}
