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
package io.vidocq.jakartaee.vauban.resources;

/**
 * The {@code java:} name a {@code @Resource} annotation denotes, after the naming rules of the Jakarta EE
 * platform (Common Annotations, {@code @Resource}; platform §5.19, the component environment).
 *
 * <p>Precedence, for an injection point (a field or a setter): {@code lookup()} as it is, then {@code name()}
 * — relative names go into {@code java:comp/env}, an absolute {@code java:} name stays as it is —, then
 * {@code mappedName()} as it is (Vidocq reads the product-specific attribute as an absolute name), then the
 * derived default: {@code java:comp/env/<binary class name>/<field or property name>}. When nothing binds that
 * derived name, it answers the platform default resource of the type ({@link ResourcePlatformDefaults}).
 *
 * <p>A class-level {@code @Resource} declares a reference instead: its name is {@code name()} in
 * {@code java:comp/env} or the derived default {@code java:comp/env/<binary class name>}, and {@code lookup()}
 * or {@code mappedName()} is the target the reference links to.
 */
final class ResourceNames {

    private static final String ENVIRONMENT = "java:comp/env/";

    private ResourceNames() {
    }

    /**
     * The name an injection point looks its resource up under.
     *
     * @param name       the {@code name()} member, empty when absent
     * @param lookup     the {@code lookup()} member, empty when absent
     * @param mappedName the {@code mappedName()} member, empty when absent
     * @param className  the binary name of the class that declares the field or method
     * @param memberName the field name, or the property name of a setter
     * @return the absolute {@code java:} name
     */
    static String injectionName(String name, String lookup, String mappedName, String className, String memberName) {
        if (!lookup.isEmpty()) {
            return lookup;
        }
        if (!name.isEmpty()) {
            return environment(name);
        }
        if (!mappedName.isEmpty()) {
            return mappedName;
        }
        return ENVIRONMENT + className + "/" + memberName;
    }

    /**
     * The JavaBeans property a setter sets, which its derived default name ends with (Jakarta EE Platform 11
     * §5.2.5): {@code setMyDatabase} sets {@code myDatabase}, and {@code setURL} sets {@code URL}.
     *
     * @param method the method name
     * @return the property name, or the method name when it is not a setter's
     */
    static String propertyName(String method) {
        if (method.length() < 4 || !method.startsWith("set") || Character.isLowerCase(method.charAt(3))) {
            return method;
        }
        String property = method.substring(3);
        boolean acronym = property.length() > 1 && Character.isUpperCase(property.charAt(1));
        return acronym ? property : Character.toLowerCase(property.charAt(0)) + property.substring(1);
    }

    /**
     * The name a class-level {@code @Resource} reference is bound under in the component environment.
     *
     * @param name      the {@code name()} member, empty when absent
     * @param className the binary name of the annotated class
     * @return the absolute {@code java:} name of the reference
     */
    static String referenceName(String name, String className) {
        return name.isEmpty() ? ENVIRONMENT + className : environment(name);
    }

    /**
     * The target a class-level reference links to: {@code lookup()} first, then {@code mappedName()}.
     *
     * @param lookup     the {@code lookup()} member, empty when absent
     * @param mappedName the {@code mappedName()} member, empty when absent
     * @return the absolute target name, or empty when the reference declares no link
     */
    static String linkTarget(String lookup, String mappedName) {
        return !lookup.isEmpty() ? lookup : mappedName;
    }

    /** A relative name goes into the component environment; an absolute {@code java:} name stays as it is. */
    private static String environment(String name) {
        return name.startsWith("java:") ? name : ENVIRONMENT + name;
    }
}
