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
package io.vidocq.runtime.junit;

import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.ClassOrdererContext;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Runs the {@code @VidocqTest} classes of one configuration together, so that the application of each
 * configuration starts once: the other classes first, then each configuration in the order its first class came.
 * The in-process support sets it as {@code junit.jupiter.testclass.order.default} when nothing else is set.
 */
public final class VidocqTestClassOrderer implements ClassOrderer {

    @Override
    public void orderClasses(ClassOrdererContext context) {
        var descriptors = context.getClassDescriptors();
        List<Class<?>> classes = new ArrayList<>();
        descriptors.forEach(descriptor -> classes.add(descriptor.getTestClass()));
        List<Class<?>> ordered = order(classes, Class::getName, Thread.currentThread().getContextClassLoader());
        IdentityHashMap<Class<?>, Integer> rank = new IdentityHashMap<>();
        for (int i = 0; i < ordered.size(); i++) {
            rank.put(ordered.get(i), i);
        }
        descriptors.sort((a, b) -> Integer.compare(rank.get(a.getTestClass()), rank.get(b.getTestClass())));
    }

    /** {@code items} grouped by configuration, the ones without one first, each group in the order it came. */
    static <T> List<T> order(List<T> items, Function<T, String> className, ClassLoader resources) {
        List<T> plain = new ArrayList<>();
        Map<TestConfiguration, List<T>> groups = new LinkedHashMap<>();
        for (T item : items) {
            Optional<TestConfiguration> configuration = TestConfiguration.of(className.apply(item), resources);
            if (configuration.isPresent()) {
                groups.computeIfAbsent(configuration.get(), _ -> new ArrayList<>()).add(item);
            } else {
                plain.add(item);
            }
        }
        List<T> ordered = new ArrayList<>(plain);
        groups.values().forEach(ordered::addAll);
        return ordered;
    }
}
