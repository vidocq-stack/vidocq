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
package io.vidocq.jakartaee.vauban.core.extensions;

import io.vidocq.jakartaee.vauban.core.bean.model.BeanDescriptor;
import io.vidocq.jakartaee.vauban.core.extensions.BceProcessor.RegisteredQualifiers;
import io.vidocq.jakartaee.vauban.core.langmodel.IndexLookup;
import io.vidocq.jakartaee.vauban.indexer.VaubanIndex;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The beans as {@code @Registration} sees them: with the injection points their class inherits.
 */
final class InheritedInjectionPoints {

    private InheritedInjectionPoints() {
        // Static phase, nothing to instantiate.
    }

    /**
     * The beans as {@code @Registration} sees them: a managed bean with the injection points its class inherits too,
     * which its descriptor leaves out, each as the {@code @Enhancement} configs of that class left it. A member a
     * superclass declares, configured through a subclass, changes that subclass's bean only (BUG-20261118-48): its
     * shared declaration in the index does not carry the change, the descriptor of the subclass's bean does, as the
     * container injects it. {@code BeanInfo.injectionPoints()} gave the declared injection points only
     * (BUG-20261118-50). The configs apply to the inherited points too: one of them may make an initializer of an
     * inherited method that declares no {@code @Inject}, which the container calls (review round 3). A point is told
     * from another by its description and the class that declares its member ({@code declaringClass}), which the
     * description names by its simple name only (review round 5); a point read back without that class is one of the
     * bean class, or of the nearest superclass that declares a member it describes.
     */
    static List<BeanDescriptor> withInheritedInjectionPoints(List<BeanDescriptor> beans, VaubanIndex index,
            Map<DotName, List<VaubanClassConfig>> modifications, RegisteredQualifiers qualifiers) {
        var discovery = new io.vidocq.jakartaee.vauban.core.bean.discovery.BeanDiscovery(index);
        discovery.setCustomQualifiers(qualifiers.types());
        var lookup = new IndexLookup(index);
        var result = new ArrayList<BeanDescriptor>(beans.size());
        for (var bean : beans) {
            var beanClass = bean.kind() == BeanDescriptor.BeanKind.MANAGED
                    ? lookup.describe(bean.beanClass()).orElse(null) : null;
            if (beanClass == null) {
                result.add(bean);
                continue;
            }
            var keyed = new java.util.LinkedHashMap<String, io.vidocq.jakartaee.vauban.core.bean.model.InjectionPointInfo>();
            bean.injectionPoints().forEach(point -> keyed.putIfAbsent(key(point, beanClass), point));
            discovery.inheritedInjectionPoints(beanClass).stream()
                    .filter(point -> !keyed.containsKey(" " + point.description()))
                    .forEach(point -> keyed.putIfAbsent(key(point, beanClass), point));
            var points = List.copyOf(keyed.values());
            var configs = modifications.get(bean.beanClass());
            if (configs != null) {
                points = EnhancementApplier.applyEnhancements(List.of(withInjectionPoints(bean, points)),
                        Map.of(bean.beanClass(), configs)).stream().findFirst()
                        .map(BeanDescriptor::injectionPoints).orElse(points);
            }
            result.add(points.equals(bean.injectionPoints()) ? bean : withInjectionPoints(bean, points));
        }
        return result;
    }

    /**
     * What tells {@code point} of a bean of class {@code beanClass} from another: its description, and the class
     * that declares its member. Read back without that class, a point the description names the bean class of is
     * the bean class's, and another one is keyed by its description alone, which an inherited point of that
     * description then matches.
     */
    private static String key(io.vidocq.jakartaee.vauban.core.bean.model.InjectionPointInfo point,
            io.vidocq.jakartaee.vauban.indexer.model.ClassInfo beanClass) {
        var declaring = point.declaringClass();
        var simpleName = beanClass.name().simpleName();
        var description = point.description();
        if (declaring == null && (description.startsWith("field " + simpleName + ".")
                || description.contains(" of " + simpleName + ".")
                || description.contains(" of " + simpleName + "("))) {
            declaring = beanClass.name();
        }
        return (declaring == null ? "" : declaring.value()) + " " + description;
    }

    private static BeanDescriptor withInjectionPoints(BeanDescriptor bean,
            List<io.vidocq.jakartaee.vauban.core.bean.model.InjectionPointInfo> points) {
        return new BeanDescriptor(bean.id(), bean.beanClass(), bean.kind(), bean.types(), bean.qualifiers(),
                bean.scope(), bean.isAlternative(), bean.priority(), bean.priorityDeclared(), points, bean.name(),
                bean.interceptorBindings(), bean.constructorBindings(), bean.interceptorBindingAnnotations(),
                bean.enhancedInjectionMethods(), bean.enhancedBindings());
    }
}
