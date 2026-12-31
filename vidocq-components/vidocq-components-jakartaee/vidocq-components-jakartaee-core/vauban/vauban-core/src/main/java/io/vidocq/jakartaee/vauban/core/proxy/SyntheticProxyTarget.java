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
package io.vidocq.jakartaee.vauban.core.proxy;

import java.util.Collection;
import java.util.Comparator;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The type the client proxy of a synthetic bean is made of, when its bean class is {@code java.lang.Object}: one of its
 * other bean types, as for a producer, whose bean class is the class that declares it. An extension registers such a
 * bean for a class the application is compiling, which it has no {@code Class} for: {@code addBean(Object.class)}, then
 * the type from the language model (BUG-20261205-71).
 *
 * <p>The start, the freeze and the annotation processor choose by this one rule, so that the start finds the proxy a
 * build wrote.
 */
public final class SyntheticProxyTarget {

    private SyntheticProxyTarget() {}

    /**
     * The type to proxy among {@code types}, raw bean types without {@code java.lang.Object}: a class before an
     * interface, then the one that stands for most of the others, as their subtype, then the first by name. The order
     * of {@code types} plays no part: the bean types of a descriptor are a set in no order.
     *
     * @param subtypeOf whether its first argument is a subtype of its second one
     */
    public static <T> Optional<T> among(Collection<T> types, Predicate<T> isInterface, BiPredicate<T, T> subtypeOf,
            Function<T, String> name) {
        Comparator<T> mostSpecific = Comparator.comparingLong(candidate ->
                types.stream().filter(other -> subtypeOf.test(candidate, other)).count());
        return types.stream().min(Comparator.comparing(isInterface::test)
                .thenComparing(mostSpecific.reversed())
                .thenComparing(name));
    }

    /**
     * {@link #among} for loaded classes: {@code beanClass} itself, unless it is {@code java.lang.Object} and one of
     * {@code types}, the raw bean types, can be proxied.
     */
    public static Class<?> of(Class<?> beanClass, Collection<Class<?>> types) {
        if (beanClass != Object.class) {
            return beanClass;
        }
        var candidates = types.stream()
                .filter(type -> type != Object.class && !type.isArray() && !type.isPrimitive()).toList();
        return SyntheticProxyTarget.<Class<?>>among(candidates, Class::isInterface,
                (type, other) -> other.isAssignableFrom(type), Class::getName).orElse(beanClass);
    }
}
