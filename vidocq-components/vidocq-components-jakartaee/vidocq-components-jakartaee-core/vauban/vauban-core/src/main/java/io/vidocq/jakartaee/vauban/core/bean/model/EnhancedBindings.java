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
package io.vidocq.jakartaee.vauban.core.bean.model;

import io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;

import java.lang.annotation.Annotation;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the {@code @Enhancement} configs made of the interceptor bindings of a class, or of one of its methods or
 * constructors. The bindings the source declares there are read from the declaration, each time they are needed: these
 * are the differences to apply to them, so that an added binding binds what the same annotation binds in the source,
 * a member alone (BUG-20261205-70), with the members it carries (BUG-20261205-74).
 *
 * @param removed the annotation types the source declares there and the extensions took away
 * @param added   the bindings the extensions added, one per type, each in place of the one of its type the source has
 */
public record EnhancedBindings(Set<DotName> removed, List<Added> added) {

    private static final String CONSTRUCTOR = "<init>";

    /** No difference. */
    public static final EnhancedBindings NONE = new EnhancedBindings(Set.of(), List.of());

    public EnhancedBindings {
        removed = Set.copyOf(removed);
        added = List.copyOf(added);
    }

    /** These differences, then those of a later config: it adds in place of the binding of its type. */
    public EnhancedBindings and(Set<DotName> moreRemoved, List<Added> moreAdded) {
        var allRemoved = new HashSet<>(removed);
        allRemoved.addAll(moreRemoved);
        var byType = new LinkedHashMap<DotName, Added>();
        for (var binding : added) {
            byType.put(binding.type(), binding);
        }
        for (var binding : moreAdded) {
            byType.put(binding.type(), binding);
        }
        return new EnhancedBindings(allRemoved, List.copyOf(byType.values()));
    }

    public boolean isEmpty() {
        return removed.isEmpty() && added.isEmpty();
    }

    /**
     * A binding an extension added.
     *
     * @param annotation the type and the members, when the extension gave the type or a language model annotation, or
     *                   when a record of the build restored it; the type alone for an instance
     * @param instance   the annotation instance the extension gave, handed back as it is, or {@code null}
     */
    public record Added(AnnotationInfo annotation, Annotation instance) {

        public static Added of(AnnotationInfo annotation) {
            return new Added(annotation, null);
        }

        public static Added of(Annotation instance) {
            return new Added(new AnnotationInfo(DotName.of(instance.annotationType().getName()), Map.of()), instance);
        }

        public DotName type() {
            return annotation.name();
        }
    }

    /**
     * The name of a method in {@link BeanDescriptor#enhancedBindings()}: the class that declares it, as a class may
     * inherit two of one signature, its name, and the descriptor of its erased parameters, which tells overloads apart.
     */
    public static String methodKey(String declaringClass, String name, String descriptor) {
        return declaringClass + "#" + name + descriptor;
    }

    /** {@link #methodKey} of a constructor. */
    public static String constructorKey(String declaringClass, String descriptor) {
        return methodKey(declaringClass, CONSTRUCTOR, descriptor);
    }

    /** The name of a class in {@link BeanDescriptor#enhancedBindings()}: the bean class, or a superclass of it. */
    public static String classKey(String className) {
        return className;
    }

    /** Whether {@code key} names a method, neither a constructor nor a class. */
    public static boolean isMethod(String key) {
        return key.indexOf('#') >= 0 && !key.contains("#" + CONSTRUCTOR + "(");
    }
}
