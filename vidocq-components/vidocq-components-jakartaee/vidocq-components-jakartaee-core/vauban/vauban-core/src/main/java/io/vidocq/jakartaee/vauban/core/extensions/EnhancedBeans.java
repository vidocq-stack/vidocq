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
import io.vidocq.jakartaee.vauban.core.bean.model.ScopeInfo;
import io.vidocq.jakartaee.vauban.indexer.VaubanIndex;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What the {@code @Enhancement} modifications make of the beans: the beans they modify, the classes they make beans,
 * the classes they bind to an interceptor, and the scope they add.
 */
final class EnhancedBeans {

    private EnhancedBeans() {
        // Static phase, nothing to instantiate.
    }

    /**
     * The beans once the {@code @Enhancement} modifications apply: the existing beans modified, plus a
     * bean for each class that was none and gained a scope.
     *
     * @param managedBean the managed bean a class of the index would be, or {@code null}
     */
    static List<BeanDescriptor> beansAfterEnhancement(
            List<BeanDescriptor> beans,
            Map<DotName, List<VaubanClassConfig>> modifications,
            java.util.function.Function<DotName, BeanDescriptor> managedBean) {
        if (modifications.isEmpty()) {
            return beans;
        }
        var result = new ArrayList<>(EnhancementApplier.applyEnhancements(beans, modifications));
        var existingBeanClasses = result.stream().map(BeanDescriptor::beanClass).collect(Collectors.toSet());
        for (var entry : modifications.entrySet()) {
            if (!existingBeanClasses.contains(entry.getKey())) {
                promotedBean(entry.getKey(), entry.getValue(), managedBean).ifPresent(promoted ->
                        result.addAll(EnhancementApplier.applyEnhancements(List.of(promoted), Map.of(entry.getKey(), entry.getValue()))));
            }
        }
        return result;
    }

    /**
     * The classes the {@code @Enhancement} modifications give an interceptor binding, on the class, a method or a
     * constructor. The build generates their {@code $$Intercepted} subclass as it does for a binding the source
     * declares: deciding from the source alone left them to the container, which defined the subclass at start
     * (BUG-20261113-13). A class of {@code index} that inherits an {@code @Inherited} one added to a superclass is
     * bound too (BUG-20261205-74).
     */
    static Set<DotName> boundByEnhancement(Map<DotName, List<VaubanClassConfig>> modifications,
            VaubanIndex index) {
        var bound = new HashSet<DotName>();
        var inherited = new HashSet<DotName>();
        modifications.forEach((name, configs) -> {
            if (EnhancementApplier.addsInterceptorBinding(configs)) {
                bound.add(name);
            }
            if (EnhancementApplier.addsInheritedBinding(configs)) {
                inherited.add(name);
            }
        });
        if (!inherited.isEmpty()) {
            for (var indexed : index.getKnownClasses()) {
                if (extendsOneOf(indexed, inherited, index)) {
                    bound.add(indexed.name());
                }
            }
        }
        return Set.copyOf(bound);
    }

    private static boolean extendsOneOf(io.vidocq.jakartaee.vauban.indexer.model.ClassInfo indexed, Set<DotName> classes,
            VaubanIndex index) {
        var superclass = indexed.superName();
        while (superclass != null && !classes.contains(superclass)) {
            superclass = index.getClassByName(superclass)
                    .map(io.vidocq.jakartaee.vauban.indexer.model.ClassInfo::superName).orElse(null);
        }
        return superclass != null;
    }

    /**
     * The managed bean a class that was no bean becomes once an {@code @Enhancement} gave it a scope,
     * or empty when it gained none or cannot be a managed bean.
     */
    private static Optional<BeanDescriptor> promotedBean(DotName beanClass, List<VaubanClassConfig> configs,
            java.util.function.Function<DotName, BeanDescriptor> managedBean) {
        var enhancedScope = enhancedScope(configs);
        if (enhancedScope == null) {
            return Optional.empty();
        }
        var bean = managedBean.apply(beanClass);
        if (bean == null) {
            return Optional.empty();
        }
        return Optional.of(new BeanDescriptor(
                bean.id(), bean.beanClass(), bean.kind(), bean.types(),
                bean.qualifiers(), enhancedScope, bean.isAlternative(),
                bean.priority(), bean.priorityDeclared(), bean.injectionPoints(), bean.name(),
                bean.interceptorBindings(), bean.constructorBindings(),
                bean.interceptorBindingAnnotations(), bean.enhancedInjectionMethods(), bean.enhancedBindings()));
    }

    /** The scope an {@code @Enhancement} added to a class, or {@code null} when it added none. */
    static ScopeInfo enhancedScope(List<VaubanClassConfig> configs) {
        for (var config : configs) {
            for (var ann : config.getAddedAnnotations()) {
                var scope = scopeOf(ann);
                if (scope != null) {
                    return scope;
                }
            }
        }
        return null;
    }

    /**
     * The scope an extension hands over through the Build Compatible Extensions API, as an annotation class: a scope
     * of an extension (such as {@code jakarta.transaction.TransactionScoped}) keeps its name and its normality, read
     * from its {@code @NormalScope} or {@code @Scope} meta-annotation (BUG-20261113-01); {@code null} when the
     * annotation is no scope.
     */
    static ScopeInfo scopeOf(Class<? extends Annotation> ann) {
        if (ann.isAnnotationPresent(jakarta.enterprise.context.NormalScope.class)) {
            return new ScopeInfo(DotName.of(ann.getName()), true);
        }
        if (ann.isAnnotationPresent(jakarta.inject.Scope.class)) {
            return new ScopeInfo(DotName.of(ann.getName()), false);
        }
        // Explicit well-known scope check (for annotations without meta-annotations)
        String name = ann.getName();
        if (name.equals("jakarta.enterprise.context.RequestScoped")
                || name.equals("jakarta.enterprise.context.ApplicationScoped")
                || name.equals("jakarta.enterprise.context.SessionScoped")
                || name.equals("jakarta.enterprise.context.ConversationScoped")) {
            return new ScopeInfo(DotName.of(name), true);
        }
        if (name.equals("jakarta.enterprise.context.Dependent")) {
            return ScopeInfo.DEPENDENT;
        }
        if (name.equals("jakarta.inject.Singleton")) {
            return ScopeInfo.SINGLETON;
        }
        return null;
    }
}
