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

import io.vidocq.jakartaee.vauban.core.bean.discovery.BeanDiscovery;
import io.vidocq.jakartaee.vauban.core.bean.model.BeanDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.EnhancedBindings;
import io.vidocq.jakartaee.vauban.core.bean.model.ScopeInfo;
import io.vidocq.jakartaee.vauban.core.bean.model.InjectionPointInfo;
import io.vidocq.jakartaee.vauban.core.bean.model.InterceptorDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.QualifierInstance;
import io.vidocq.jakartaee.vauban.core.langmodel.LangModelAnnotations;
import io.vidocq.jakartaee.vauban.core.loading.DeploymentClasses;
import io.vidocq.jakartaee.vauban.indexer.VaubanIndex;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.AnnotationMember;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Applies recorded {@code @Enhancement} modifications ({@link VaubanClassConfig} and its
 * field/method/parameter configs) back onto bean, interceptor and observer descriptors.
 * Extracted from {@link BceProcessor} (which stays the facade and delegates).
 *
 * <p>Also hosts the annotation bridge this application step relies on: qualifier /
 * interceptor-binding detection on added annotations, and {@code AnnotationInfo} ↔
 * {@link QualifierInstance} conversion.
 */
final class EnhancementApplier {

    private static final String VALUE = "value";
    private static final DotName PRIORITY = DotName.of("jakarta.annotation.Priority");

    private EnhancementApplier() {
    }

    static List<InterceptorDescriptor> applyInterceptorEnhancements(
            List<InterceptorDescriptor> interceptors,
            Map<DotName, List<VaubanClassConfig>> modifications) {
        if (modifications.isEmpty()) return interceptors;

        var result = new ArrayList<InterceptorDescriptor>(interceptors.size());
        for (var descriptor : interceptors) {
            var configs = modifications.get(descriptor.interceptorClass());
            result.add(configs == null || configs.isEmpty() ? descriptor : withEnhancedPriority(descriptor, configs));
        }
        return result;
    }

    /**
     * The interceptor with the priority the enhancements leave it, in their order: one that removes its
     * {@code @Priority} disables it (BUG-20261113-15), and the last {@code @Priority} added gives it its value, added
     * as an annotation type, a language-model annotation or an annotation instance alike. Only the language-model
     * form was read, so an extension that replaced the priority with an annotation instance, as a portable
     * extension would, changed nothing (BUG-20261113-12).
     */
    private static InterceptorDescriptor withEnhancedPriority(InterceptorDescriptor descriptor,
                                                              List<VaubanClassConfig> configs) {
        int priority = descriptor.priority();
        boolean enabled = descriptor.enabled();
        for (var config : configs) {
            if (enabled && removesPriority(config, priority)) {
                enabled = false;
            }
            for (var annotation : config.getAddedAnnotationsIndexed()) {
                if (PRIORITY.equals(annotation.name())) {
                    priority = priorityValue(annotation);
                    enabled = true;
                }
            }
        }
        if (priority == descriptor.priority() && enabled == descriptor.enabled()) {
            return descriptor;
        }
        return new InterceptorDescriptor(descriptor.interceptorClass(), descriptor.bindings(),
                descriptor.aroundInvokeMethod(), descriptor.aroundConstructMethod(), priority, enabled,
                descriptor.bindingAnnotations());
    }

    /** The {@code int} value of an added {@code @Priority}, or {@code 0} when it carries none. */
    private static int priorityValue(io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo priority) {
        return priority.member(VALUE) instanceof io.vidocq.jakartaee.vauban.indexer.model.AnnotationValue.IntVal(var value)
                ? value : 0;
    }

    /**
     * Apply enhancement modifications to bean descriptors. Returns the modified list.
     *
     * <p>A class that gains {@code @Vetoed} through an enhancement is excluded entirely —
     * bean discovery must see the enhanced annotations, so an added {@code @Vetoed} has the
     * same effect as a source-level one (CDI 4.1). This covers index-discovered beans; classes
     * vetoed before discovery are already filtered by {@code BeanDiscovery.isVetoed}.
     */
    static List<BeanDescriptor> applyEnhancements(
            List<BeanDescriptor> descriptors,
            Map<DotName, List<VaubanClassConfig>> modifications) {

        if (modifications.isEmpty()) return descriptors;

        var result = new ArrayList<BeanDescriptor>(descriptors.size());
        for (var bean : descriptors) {
            var configs = modifications.get(bean.beanClass());
            if (configs == null || configs.isEmpty()) {
                result.add(bean);
            } else if (!addsVeto(configs)) {
                result.add(applyClassConfigs(bean, configs));
            }
        }
        return result;
    }

    /** True when any enhancement config adds {@code @Vetoed} at class level. */
    private static boolean addsVeto(List<VaubanClassConfig> configs) {
        for (var config : configs) {
            if (config.getAddedAnnotations().contains(jakarta.enterprise.inject.Vetoed.class)) {
                return true;
            }
            for (var annInfo : config.getAddedAnnotationInfos()) {
                if ("jakarta.enterprise.inject.Vetoed".equals(annInfo.name())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Apply enhancement modifications to observer descriptors. Returns the modified list.
     * Parameter-level modifications on observer method parameters update observer qualifiers.
     * An observer whose observed parameter loses {@code @Observes} or {@code @ObservesAsync}, with every annotation or
     * alone, is removed.
     */
    static List<ObserverDescriptor> applyObserverEnhancements(
            List<ObserverDescriptor> observers,
            Map<DotName, List<VaubanClassConfig>> modifications) {

        if (modifications.isEmpty()) return observers;

        var result = new ArrayList<ObserverDescriptor>(observers.size());
        for (var observer : observers) {
            var configs = modifications.get(observer.declaringClass());
            if (configs == null || configs.isEmpty()) {
                result.add(observer);
                continue;
            }
            var modified = applyObserverConfigs(observer, configs);
            if (modified != null) {
                result.add(modified);
            }
            // null means the observer was removed: its parameter lost @Observes
        }
        return result;
    }

    private static ObserverDescriptor applyObserverConfigs(ObserverDescriptor observer, List<VaubanClassConfig> configs) {
        var qualifiers = new LinkedHashSet<>(observer.qualifiers());
        boolean removed = false;

        for (var config : configs) {
            for (var methodConfig : config.getMethodConfigs()) {
                if (methodConfig.isModified() && configures(methodConfig, observer)) {
                    if (losesObserves(methodConfig)) {
                        return null;
                    }
                    removed |= applyObservedParameterConfig(methodConfig, qualifiers);
                }
            }
        }

        if (removed && qualifiers.isEmpty()) {
            return null; // Observer removed
        }

        return new ObserverDescriptor(
                observer.declaringClass(), observer.methodName(), observer.eventType(),
                List.copyOf(qualifiers), observer.async(), observer.priority(),
                observer.reception(), observer.transactionPhase(), observer.syntheticInvoker(),
                observer.parameterTypes()
        );
    }

    /** Whether {@code methodConfig} is the one of the method of {@code observer}, and not of an overload of it. */
    private static boolean configures(VaubanMethodConfig methodConfig, ObserverDescriptor observer) {
        if (!methodConfig.info().name().equals(observer.methodName())) {
            return false;
        }
        // An observer method has a parameter: no type means that the descriptor does not tell them
        return observer.parameterTypes().isEmpty() || observer.parameterTypes().equals(
                methodConfig.info().parameters().stream()
                        .map(parameter -> String.valueOf(BeanDiscovery.erasedName(
                                LangModelTypeMapper.toIndexType(parameter.type()))))
                        .toList());
    }

    /** Whether a parameter of the method had {@code @Observes} or {@code @ObservesAsync}, lost it and did not regain one. */
    private static boolean losesObserves(VaubanMethodConfig methodConfig) {
        return methodConfig.getParameterConfigs().stream().anyMatch(parameter ->
                parameter.info().annotations().stream()
                        .filter(annotation -> isObserves(annotation.name()))
                        .anyMatch(annotation -> parameter.isAllAnnotationsRemoved() || parameter.getRemovePredicates()
                                .stream().anyMatch(predicate -> predicate.test(annotation)))
                        && parameter.getAddedAnnotationClasses().stream().noneMatch(added -> isObserves(added.getName()))
                        && parameter.getAddedAnnotations().stream().noneMatch(added -> isObserves(added.name())));
    }

    private static boolean isObserves(String annotationName) {
        return annotationName.equals(Observes.class.getName()) || annotationName.equals(ObservesAsync.class.getName());
    }

    /**
     * Applies the modifications of the observed event parameter — the first parameter of the
     * observer method — to the observer's qualifiers.
     *
     * @return whether they removed all its annotations, {@code @Observes} or {@code @ObservesAsync}
     *         included, which removes the observer once no qualifier is left
     */
    private static boolean applyObservedParameterConfig(VaubanMethodConfig methodConfig,
                                                        Set<QualifierInstance> qualifiers) {
        var parameterConfigs = methodConfig.getParameterConfigs();
        if (parameterConfigs.isEmpty() || !parameterConfigs.getFirst().isModified()) {
            return false;
        }
        var paramConfig = parameterConfigs.getFirst();
        boolean removed = paramConfig.isAllAnnotationsRemoved();
        if (removed) {
            qualifiers.clear();
        }
        removeMatching(qualifiers, paramConfig.getRemovePredicates());

        boolean hasExplicit = false;
        for (var annClass : paramConfig.getAddedAnnotationClasses()) {
            var qName = DotName.of(annClass.getName());
            qualifiers.add(new QualifierInstance(qName, Map.of()));
            hasExplicit |= isExplicitObserverQualifier(qName);
        }
        for (var annInfo : paramConfig.getAddedAnnotations()) {
            var qi = annotationInfoToQualifier(annInfo);
            qualifiers.add(qi);
            hasExplicit |= isExplicitObserverQualifier(qi.annotationName());
        }
        if (hasExplicit) {
            removeDefault(qualifiers);
        }
        return removed;
    }

    /** A qualifier that makes an observed parameter lose {@code @Default}: neither {@code @Any}, {@code @Named} nor {@code @Default}. */
    private static boolean isExplicitObserverQualifier(DotName name) {
        return !name.equals(QualifierInstance.ANY_NAME) && !name.equals(QualifierInstance.NAMED_NAME)
                && !name.equals(QualifierInstance.DEFAULT_NAME);
    }

    /** A qualifier that makes a bean class lose {@code @Default}: neither {@code @Any} nor {@code @Named}. */
    private static boolean isExplicitClassQualifier(DotName name) {
        return !name.equals(QualifierInstance.ANY_NAME) && !name.equals(QualifierInstance.NAMED_NAME);
    }

    private static void removeDefault(Set<QualifierInstance> qualifiers) {
        qualifiers.removeIf(q -> q.annotationName().equals(QualifierInstance.DEFAULT_NAME));
    }

    /** Removes every qualifier one of {@code predicates} matches, as the extension's {@code removeAnnotation} asked. */
    private static void removeMatching(Set<QualifierInstance> qualifiers, List<Predicate<AnnotationInfo>> predicates) {
        for (var predicate : predicates) {
            qualifiers.removeIf(q -> {
                var annInfo = qualifierToAnnotationInfo(q);
                return annInfo != null && predicate.test(annInfo);
            });
        }
    }

    /**
     * The qualifier an added annotation stands for, with the member values of the instance an
     * extension gave, when it gave one (BUG-20261008-05).
     */
    private static QualifierInstance qualifierOf(Class<? extends Annotation> type, Annotation instance) {
        return instance != null
                ? QualifierInstance.from(io.vidocq.jakartaee.vauban.core.annotation.AnnotationValues.infoOf(instance))
                : new QualifierInstance(DotName.of(type.getName()), Map.of());
    }

    /**
     * The name an added {@code @Named} gives the bean — its value, or the default name when it has
     * none — or {@code null} when the configs add no {@code @Named}.
     */
    private static String addedName(List<VaubanClassConfig> configs) {
        String name = null;
        for (var config : configs) {
            for (var info : config.getAddedAnnotationsIndexed()) {
                if (info.name().equals(QualifierInstance.NAMED_NAME)) {
                    var value = namedValue(info, config);
                    if (!value.isEmpty()) name = value;
                }
            }
        }
        return name;
    }

    /** The value of an added {@code @Named}, or the default name of the class when it has none. */
    private static String namedValue(io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo named, VaubanClassConfig config) {
        var value = named.member(VALUE) instanceof io.vidocq.jakartaee.vauban.indexer.model.AnnotationValue.StringVal(var text)
                ? text : "";
        if (value.isEmpty() && config.info() != null) {
            var simpleName = config.info().simpleName();
            value = Character.toLowerCase(simpleName.charAt(0)) + simpleName.substring(1);
        }
        return value;
    }

    /** The collections of a bean descriptor an enhancement changes, copied so that they can be. */
    private record BeanEnhancement(Set<QualifierInstance> qualifiers, Set<DotName> interceptorBindings,
                                   List<InjectionPointInfo> injectionPoints, Set<String> enhancedInjectionMethods,
                                   Map<String, EnhancedBindings> enhancedBindings) {

        static BeanEnhancement of(BeanDescriptor bean) {
            return new BeanEnhancement(new LinkedHashSet<>(bean.qualifiers()),
                    new LinkedHashSet<>(bean.interceptorBindings()),
                    new ArrayList<>(bean.injectionPoints()),
                    new LinkedHashSet<>(bean.enhancedInjectionMethods()),
                    new LinkedHashMap<>(bean.enhancedBindings()));
        }
    }

    private static BeanDescriptor applyClassConfigs(BeanDescriptor bean, List<VaubanClassConfig> configs) {
        var enhanced = BeanEnhancement.of(bean);
        for (var config : configs) {
            applyClassAnnotations(config, enhanced);
            applyMemberConfigs(config, enhanced);
        }
        var qualifiers = enhanced.qualifiers();

        // A bean that keeps no qualifier has @Default, as discovery gives it to a class that declares none:
        // removeAllAnnotations took the built-in ones with the declared ones (BUG-20261118-63)
        if (qualifiers.isEmpty() && configs.stream().anyMatch(VaubanClassConfig::isAllAnnotationsRemoved)) {
            qualifiers.add(QualifierInstance.DEFAULT);
        }
        // Re-add @Any if qualifiers were modified and it was there before
        if (!qualifiers.isEmpty() && qualifiers.stream().noneMatch(QualifierInstance::isAny)
                && bean.qualifiers().stream().anyMatch(QualifierInstance::isAny)) {
            qualifiers.add(QualifierInstance.ANY);
        }

        // An added @Named names the bean, and its qualifier carries that name, as discovery gives it
        var name = bean.name();
        var addedName = addedName(configs);
        if (addedName != null) {
            name = addedName;
            qualifiers.removeIf(q -> q.annotationName().equals(QualifierInstance.NAMED_NAME));
            qualifiers.add(new QualifierInstance(QualifierInstance.NAMED_NAME,
                    Map.of(VALUE, new io.vidocq.jakartaee.vauban.indexer.model.AnnotationValue.StringVal(addedName))));
        }

        var priority = priorityAfter(bean, configs);
        return new BeanDescriptor(
                bean.id(), bean.beanClass(), bean.kind(), bean.types(),
                qualifiers, scopeAfter(bean, configs), bean.isAlternative(), priority.orElse(0), priority.isPresent(),
                enhanced.injectionPoints(), name, enhanced.interceptorBindings(),
                bean.constructorBindings(), bean.interceptorBindingAnnotations(),
                enhanced.enhancedInjectionMethods(), enhanced.enhancedBindings()
        );
    }

    /**
     * The scope of a managed bean once the configs ran, in their order: a scope a config adds replaces the one the
     * class declares when a config removed that one (BUG-20261118-62). Discovery reads the scope from the index, where
     * the removed annotation still is: a removal exists only here.
     *
     * <p>A scope added next to the one the class keeps changes nothing, as before, and neither does a removal no
     * addition follows. A scope the bean takes from a stereotype is not on the class: only
     * {@code removeAllAnnotations}, which removes the stereotype as well, takes it.
     */
    private static ScopeInfo scopeAfter(BeanDescriptor bean, List<VaubanClassConfig> configs) {
        var scope = bean.scope();
        if (bean.kind() != BeanDescriptor.BeanKind.MANAGED || scope == null) {
            return scope;
        }
        var declared = new SimpleAnnotationInfo(scope.annotationName().value(), Map.of());
        var target = configs.getFirst().info();
        boolean onTheClass = target == null
                || target.hasAnnotation(annotation -> declared.name().equals(annotation.name()));
        boolean removed = false;
        for (var config : configs) {
            removed |= config.isAllAnnotationsRemoved() || (onTheClass
                    && config.getRemovePredicates().stream().anyMatch(predicate -> predicate.test(declared)));
            if (removed) {
                for (var added : config.getAddedAnnotations()) {
                    var addedScope = BceProcessor.scopeOf(added);
                    if (addedScope != null) {
                        return addedScope;
                    }
                }
            }
        }
        return scope;
    }

    /**
     * The priority of the bean once the configs ran, in their order: a {@code @Priority} one removes is gone unless a
     * later call adds one again, and one added in any form gives its value (BUG-20261113-15). Discovery reads the
     * added ones from the enriched index already; a removal exists only here.
     *
     * <p>A priority the bean takes from a stereotype is not on the class: a predicate that removes {@code @Priority}
     * from the class leaves it, and only {@code removeAllAnnotations}, which removes the stereotype as well, takes it.
     */
    private static OptionalInt priorityAfter(BeanDescriptor bean, List<VaubanClassConfig> configs) {
        var priority = bean.priorityDeclared() ? OptionalInt.of(bean.priority()) : OptionalInt.empty();
        var target = configs.getFirst().info();
        boolean onTheClass = target == null || target.hasAnnotation(annotation -> PRIORITY.value().equals(annotation.name()));
        for (var config : configs) {
            if (priority.isPresent() && (config.isAllAnnotationsRemoved()
                    || (onTheClass && removesPriority(config, priority.getAsInt())))) {
                priority = OptionalInt.empty();
            }
            for (var added : config.getAddedAnnotationsIndexed()) {
                if (PRIORITY.equals(added.name())) {
                    priority = OptionalInt.of(priorityValue(added));
                    onTheClass = true;
                }
            }
        }
        return priority;
    }

    /** Whether the config removes a {@code @Priority(value)} from its class. */
    private static boolean removesPriority(VaubanClassConfig config, int value) {
        if (config.isAllAnnotationsRemoved()) {
            return true;
        }
        var priority = new SimpleAnnotationInfo(PRIORITY.value(),
                Map.of(VALUE, io.vidocq.jakartaee.vauban.core.langmodel.BuiltAnnotationMember.ofInt(value)));
        return config.getRemovePredicates().stream().anyMatch(predicate -> predicate.test(priority));
    }

    /** The class-level removals and additions of one config: qualifiers and interceptor bindings. */
    private static void applyClassAnnotations(VaubanClassConfig config, BeanEnhancement enhanced) {
        removeMatching(enhanced.qualifiers(), config.getRemovePredicates());
        if (config.isAllAnnotationsRemoved()) {
            enhanced.qualifiers().clear();
            enhanced.interceptorBindings().clear();
        }
        addClassQualifiers(config, enhanced.qualifiers());
        addClassInterceptorBindings(config, enhanced);
    }

    /**
     * Class-level annotation additions — only annotations that are actually qualifiers land in the
     * qualifier set. Scopes / stereotypes / bean-defining annotations are handled separately (index
     * rebuild + scope re-extraction) so they must not pollute qualifiers nor evict {@code @Default}.
     */
    private static void addClassQualifiers(VaubanClassConfig config, Set<QualifierInstance> qualifiers) {
        boolean classHasExplicit = false;
        for (var ann : config.getAddedAnnotations()) {
            if (isQualifierAnnotation(ann)) {
                qualifiers.add(qualifierOf(ann, config.getAddedAnnotationInstance(ann)));
                classHasExplicit |= isExplicitClassQualifier(DotName.of(ann.getName()));
            }
        }
        for (var annInfo : config.getAddedAnnotationInfos()) {
            if (isQualifierAnnotationInfo(annInfo)) {
                var qi = annotationInfoToQualifier(annInfo);
                qualifiers.add(qi);
                classHasExplicit |= isExplicitClassQualifier(qi.annotationName());
            }
        }
        if (classHasExplicit) {
            removeDefault(qualifiers);
        }
    }

    /**
     * Class-level {@code @InterceptorBinding} additions, propagated to the bean's interceptor
     * bindings so they take part in interceptor resolution. Without this, a BCE that uses
     * {@code ClassConfig.addAnnotation(SomeBinding.class)} to mark a bean class with a marker
     * interceptor binding (e.g. SmallRye's {@code @FaultToleranceBinding} pattern) is silently
     * ignored — the binding never reaches {@code BeanDescriptor.interceptorBindings()}, so
     * {@code InterceptorBeanWrapper} and {@code InterceptorManager} never wire the corresponding
     * {@code @Interceptor}.
     */
    private static void addClassInterceptorBindings(VaubanClassConfig config, BeanEnhancement enhanced) {
        for (var binding : addedBindings(config)) {
            enhanced.interceptorBindings().add(binding.type());
        }
    }

    /**
     * The managed beans with what the extensions made of the bindings of their class and of its superclasses, the
     * frozen additions included. The bindings of a class were known by their names alone, so that their members selected no
     * interceptor (BUG-20261205-74).
     *
     * @param patch what the build froze, its class entries; the others are among {@code modifications}
     */
    static List<BeanDescriptor> withClassBindings(List<BeanDescriptor> beans,
            Map<DotName, List<VaubanClassConfig>> modifications,
            Map<DotName, List<io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo>> patch, VaubanIndex index) {
        var changes = classBindings(modifications, patch);
        if (changes.isEmpty()) {
            return beans;
        }
        var result = new ArrayList<BeanDescriptor>(beans.size());
        for (var bean : beans) {
            result.add(bean.kind() == BeanDescriptor.BeanKind.MANAGED ? withClassBindings(bean, changes, index) : bean);
        }
        return result;
    }

    /** {@code bean} with the {@code changes} of its class and of the superclasses the index holds. */
    private static BeanDescriptor withClassBindings(BeanDescriptor bean, Map<DotName, EnhancedBindings> changes,
            VaubanIndex index) {
        var enhancedBindings = new LinkedHashMap<>(bean.enhancedBindings());
        var current = bean.beanClass();
        while (current != null) {
            var change = changes.get(current);
            if (change != null) {
                enhancedBindings.put(EnhancedBindings.classKey(current.value()), change);
            }
            var indexed = index.getClassByName(current);
            current = indexed.isPresent() ? indexed.get().superName() : null;
        }
        return enhancedBindings.size() == bean.enhancedBindings().size() ? bean
                : withChangedClass(bean, enhancedBindings);
    }

    /**
     * {@code bean} without the class-level bindings the {@code enhancedBindings} removed, those they carry included
     * (BUG-20261205-76), and with those they added, which the removal of a later config took from its names.
     */
    private static BeanDescriptor withChangedClass(BeanDescriptor bean, Map<String, EnhancedBindings> enhancedBindings) {
        var lost = lostBindings(bean, enhancedBindings);
        var names = new LinkedHashSet<>(bean.interceptorBindings());
        names.removeAll(lost);
        var change = enhancedBindings.get(EnhancedBindings.classKey(bean.beanClass().value()));
        if (change != null) {
            for (var binding : change.added()) {
                names.add(binding.type());
            }
        }
        var annotations = new ArrayList<Annotation>();
        for (var annotation : bean.interceptorBindingAnnotations()) {
            if (!lost.contains(DotName.of(annotation.annotationType().getName()))) {
                annotations.add(annotation);
            }
        }
        return new BeanDescriptor(
                bean.id(), bean.beanClass(), bean.kind(), bean.types(),
                bean.qualifiers(), bean.scope(), bean.isAlternative(), bean.priority(), bean.priorityDeclared(),
                bean.injectionPoints(), bean.name(), names,
                bean.constructorBindings(), annotations,
                bean.enhancedInjectionMethods(), enhancedBindings);
    }

    private static Set<DotName> lostBindings(BeanDescriptor bean, Map<String, EnhancedBindings> enhancedBindings) {
        try {
            return io.vidocq.jakartaee.vauban.core.interceptor.InterceptorManager.lostClassBindings(
                    DeploymentClasses.load(bean.beanClass().value()), enhancedBindings);
        } catch (ClassNotFoundException _) {
            // Nothing intercepts a bean whose class does not load
            return Set.of();
        }
    }

    /** What the configs and the frozen additions made of the class-level bindings, by class. */
    private static Map<DotName, EnhancedBindings> classBindings(Map<DotName, List<VaubanClassConfig>> modifications,
            Map<DotName, List<io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo>> patch) {
        var changes = new HashMap<DotName, EnhancedBindings>();
        for (var entry : modifications.entrySet()) {
            var change = EnhancedBindings.NONE;
            for (var config : entry.getValue()) {
                change = change.and(removedBindings(config), addedBindings(config));
            }
            if (!change.isEmpty()) {
                changes.put(entry.getKey(), change);
            }
        }
        for (var entry : patch.entrySet()) {
            boolean ofAClass = EnhancementPatchSerializer.owner(entry.getKey()).equals(entry.getKey());
            var added = ofAClass ? frozenBindings(entry.getValue()) : List.<EnhancedBindings.Added>of();
            if (!added.isEmpty()) {
                changes.put(entry.getKey(),
                        changes.getOrDefault(entry.getKey(), EnhancedBindings.NONE).and(Set.of(), added));
            }
        }
        return changes;
    }

    private static List<EnhancedBindings.Added> frozenBindings(
            List<io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo> annotations) {
        return annotations.stream().filter(annotation -> isInterceptorBinding(annotation.name().value()))
                .map(EnhancedBindings.Added::of).toList();
    }

    /** Field-level modifications update injection points; method-level ones bindings and injection points too. */
    private static void applyMemberConfigs(VaubanClassConfig config, BeanEnhancement enhanced) {
        for (var fieldConfig : config.getFieldConfigs()) {
            if (fieldConfig.isModified()) {
                applyFieldEnhancement(fieldConfig, enhanced.injectionPoints());
            }
        }
        for (var methodConfig : config.getMethodConfigs()) {
            if (methodConfig.isModified()) {
                applyMethodConfig(methodConfig, enhanced);
            }
        }
    }

    private static void applyMethodConfig(VaubanMethodConfig methodConfig, BeanEnhancement enhanced) {
        applyMethodBindings(methodConfig, enhanced.enhancedBindings());

        // An initializer method or a bean constructor: every parameter of either is an injection point (CDI 3.5.1,
        // 3.7.1), so an @Inject the enhancement adds makes them part of the bean's metadata (CDI 13.5.1).
        boolean injected = !methodConfig.info().isStatic()
                && hasAnnotation(methodConfig, jakarta.inject.Inject.class);
        boolean injectAdded = injected && hasAddedAnnotation(methodConfig, jakarta.inject.Inject.class);
        if (injectAdded && !methodConfig.info().isConstructor()) {
            enhanced.enhancedInjectionMethods().add(initializerMethodKey(methodConfig));
        }

        var parameterConfigs = methodConfig.getParameterConfigs();
        for (int i = 0; i < parameterConfigs.size(); i++) {
            var paramConfig = parameterConfigs.get(i);
            if (paramConfig.isModified() || injectAdded) {
                applyParameterEnhancement(methodConfig, paramConfig, i, injected, enhanced.injectionPoints());
            }
        }
    }

    private static void applyFieldEnhancement(VaubanFieldConfig fieldConfig,
                                               List<InjectionPointInfo> injectionPoints) {
        String description = InjectionPointInfo.fieldDescription(
                indexedSimpleName(fieldConfig.info().declaringClass().name()), fieldConfig.info().name());
        var declaringClass = DotName.of(fieldConfig.info().declaringClass().name());
        int existingIndex = findPoint(injectionPoints, InjectionPointInfo.InjectionKind.FIELD, description,
                declaringClass);
        var sourceInject = fieldConfig.info().annotation(jakarta.inject.Inject.class);
        boolean removedInject = fieldConfig.isAllAnnotationsRemoved()
                || (sourceInject != null && fieldConfig.getRemovePredicates().stream().anyMatch(p -> p.test(sourceInject)));
        boolean injected = hasAddedAnnotation(fieldConfig, jakarta.inject.Inject.class)
                || (sourceInject != null && !removedInject);
        if (!injected) {
            if (existingIndex >= 0) injectionPoints.remove(existingIndex);
            return;
        }

        var existing = existingIndex >= 0 ? injectionPoints.get(existingIndex) : null;
        var declared = existing == null
                ? sourceQualifiers(fieldConfig.info().annotations())
                : new LinkedHashSet<>(existing.declaredQualifiers());
        if (fieldConfig.isAllAnnotationsRemoved()) declared.clear();
        removeMatching(declared, fieldConfig.getRemovePredicates());
        addQualifiers(declared, fieldConfig.getAddedAnnotations(), fieldConfig.getAddedAnnotationInfos(),
                fieldConfig.getAddedAnnotationInstances());
        completeDeclaredQualifiers(declared);
        var resolved = completedQualifiers(declared);

        var requiredType = existing == null
                ? LangModelTypeMapper.toIndexType(fieldConfig.info().type())
                : existing.requiredType();
        var point = new InjectionPointInfo(requiredType, resolved, declared,
                InjectionPointInfo.InjectionKind.FIELD, description, declaringClass);
        if (existingIndex >= 0) injectionPoints.set(existingIndex, point);
        else injectionPoints.add(point);
    }

    /**
     * What a config makes of the interceptor bindings of its method or constructor: those it removes, then those it
     * adds. They stay with that member, where those of the source are: added to the bindings of the bean, they bound
     * all its methods (BUG-20261205-70).
     *
     * <p>A removal takes away what the source declares, and leaves what another extension added, as the phases after
     * {@code @Enhancement} see the class ({@link EnhancedClasses}). The order of the configs then plays no part,
     * and a start that runs the extension that removes, the others frozen, gives what running them all gives.
     */
    private static void applyMethodBindings(VaubanMethodConfig config, Map<String, EnhancedBindings> enhancedBindings) {
        var key = bindingsKey(config);
        var removed = new LinkedHashSet<DotName>();
        for (var name : config.getRemovedAnnotations()) {
            removed.add(DotName.of(name));
        }
        var change = enhancedBindings.getOrDefault(key, EnhancedBindings.NONE).and(removed, addedBindings(config));
        if (!change.isEmpty()) {
            enhancedBindings.put(key, change);
        }
    }

    private static List<EnhancedBindings.Added> addedBindings(VaubanMethodConfig config) {
        return addedBindings(config.getAddedAnnotations(), config.getAddedAnnotationInstances(),
                config.getAddedAnnotationInfos());
    }

    private static List<EnhancedBindings.Added> addedBindings(VaubanClassConfig config) {
        return addedBindings(config.getAddedAnnotations(), config.getAddedAnnotationInstances(),
                config.getAddedAnnotationInfos());
    }

    /** The interceptor bindings a config adds, in each form {@code addAnnotation} takes. */
    private static List<EnhancedBindings.Added> addedBindings(Set<Class<? extends Annotation>> types,
            List<Annotation> instances, List<AnnotationInfo> infos) {
        var bindings = new ArrayList<EnhancedBindings.Added>();
        for (var type : types) {
            if (isInterceptorBindingAnnotation(type)) {
                bindings.add(EnhancedBindings.Added.of(new io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo(
                        DotName.of(type.getName()), Map.of())));
            }
        }
        // An annotation given as an instance is among the types above too: the instance, with its members, comes after
        for (var instance : instances) {
            if (isInterceptorBindingAnnotation(instance.annotationType())) {
                bindings.add(EnhancedBindings.Added.of(instance));
            }
        }
        for (var info : infos) {
            if (isInterceptorBindingAnnotationInfo(info)) {
                bindings.add(EnhancedBindings.Added.of(LangModelAnnotations.toIndex(info)));
            }
        }
        return bindings;
    }

    private static String bindingsKey(VaubanMethodConfig config) {
        var method = config.info();
        var declaringClass = method.declaringClass().name();
        var parameterTypes = new ArrayList<io.vidocq.jakartaee.vauban.indexer.model.TypeInfo>();
        for (var parameter : method.parameters()) {
            parameterTypes.add(LangModelTypeMapper.toIndexType(parameter.type()));
        }
        var descriptor = InjectionPointInfo.methodDescriptor(parameterTypes);
        return method.isConstructor() ? EnhancedBindings.constructorKey(declaringClass, descriptor)
                : EnhancedBindings.methodKey(declaringClass, method.name(), descriptor);
    }

    private static void applyParameterEnhancement(VaubanMethodConfig methodConfig,
            VaubanParameterConfig parameterConfig, int index, boolean injected,
            List<InjectionPointInfo> injectionPoints) {
        var method = methodConfig.info();
        var kind = method.isConstructor()
                ? InjectionPointInfo.InjectionKind.CONSTRUCTOR_PARAMETER
                : InjectionPointInfo.InjectionKind.METHOD_PARAMETER;
        var description = InjectionPointInfo.parameterDescription(
                indexedSimpleName(method.declaringClass().name()),
                method.isConstructor() ? null : method.name(), index,
                method.parameters().stream()
                        .map(parameter -> LangModelTypeMapper.toIndexType(parameter.type())).toList());
        var declaringClass = DotName.of(method.declaringClass().name());
        int existingIndex = findPoint(injectionPoints, kind, description, declaringClass);
        if (existingIndex < 0 && !injected) return;

        var existing = existingIndex >= 0 ? injectionPoints.get(existingIndex) : null;
        var declared = existing == null
                ? sourceQualifiers(parameterConfig.info().annotations())
                : new LinkedHashSet<>(existing.declaredQualifiers());
        if (parameterConfig.isAllAnnotationsRemoved()) declared.clear();
        removeMatching(declared, parameterConfig.getRemovePredicates());
        addQualifiers(declared, parameterConfig.getAddedAnnotationClasses(),
                parameterConfig.getAddedAnnotations(), parameterConfig.getAddedAnnotationInstances());
        completeDeclaredQualifiers(declared);
        var resolved = completedQualifiers(declared);

        var requiredType = existing == null
                ? LangModelTypeMapper.toIndexType(parameterConfig.info().type())
                : existing.requiredType();
        var point = new InjectionPointInfo(requiredType, resolved, declared, kind, description, declaringClass);
        if (existingIndex >= 0) injectionPoints.set(existingIndex, point);
        else injectionPoints.add(point);
    }

    /**
     * The point of the member a config targets: its description, which names the declaring class by its simple name,
     * and that class when the point knows it. A config of an inherited {@code q.X.dep} replaced the point of the bean
     * class's own {@code p.X.dep} (BUG-20261118-50, review round 5).
     */
    private static int findPoint(List<InjectionPointInfo> points,
            InjectionPointInfo.InjectionKind kind, String description, DotName declaringClass) {
        for (int i = 0; i < points.size(); i++) {
            var point = points.get(i);
            if (point.kind() == kind && point.description().equals(description)
                    && (point.declaringClass() == null || point.declaringClass().equals(declaringClass))) {
                return i;
            }
        }
        return -1;
    }

    private static java.util.SequencedSet<QualifierInstance> sourceQualifiers(
            java.util.Collection<AnnotationInfo> annotations) {
        var qualifiers = new LinkedHashSet<QualifierInstance>();
        annotations.stream().filter(EnhancementApplier::isQualifierAnnotationInfo)
                .map(EnhancementApplier::annotationInfoToQualifier).forEach(qualifiers::add);
        return qualifiers;
    }

    private static void completeDeclaredQualifiers(Set<QualifierInstance> qualifiers) {
        boolean explicit = qualifiers.stream().anyMatch(q -> !q.annotationName().equals(QualifierInstance.ANY_NAME)
                && !q.annotationName().equals(QualifierInstance.DEFAULT_NAME));
        if (explicit) {
            qualifiers.removeIf(q -> q.annotationName().equals(QualifierInstance.DEFAULT_NAME));
        } else {
            qualifiers.add(QualifierInstance.DEFAULT);
        }
    }

    private static Set<QualifierInstance> completedQualifiers(Set<QualifierInstance> declared) {
        var qualifiers = new LinkedHashSet<>(declared);
        qualifiers.add(QualifierInstance.ANY);
        return qualifiers;
    }

    private static void addQualifiers(Set<QualifierInstance> qualifiers,
            Set<Class<? extends Annotation>> classes, List<AnnotationInfo> infos,
            List<Annotation> instances) {
        var instanceNames = instances.stream().map(a -> a.annotationType().getName())
                .collect(java.util.stream.Collectors.toSet());
        for (var annotation : classes) {
            if (isQualifierAnnotation(annotation) && !instanceNames.contains(annotation.getName())) {
                qualifiers.add(new QualifierInstance(DotName.of(annotation.getName()), Map.of()));
            }
        }
        for (var annotation : infos) {
            if (isQualifierAnnotationInfo(annotation)) qualifiers.add(annotationInfoToQualifier(annotation));
        }
        for (var annotation : instances) {
            if (isQualifierAnnotation(annotation.annotationType())) {
                qualifiers.add(QualifierInstance.from(
                        io.vidocq.jakartaee.vauban.core.annotation.AnnotationValues.infoOf(annotation)));
            }
        }
    }

    private static boolean hasAddedAnnotation(VaubanFieldConfig config, Class<? extends Annotation> type) {
        return config.getAddedAnnotations().contains(type)
                || config.getAddedAnnotationInfos().stream().anyMatch(a -> a.name().equals(type.getName()))
                || config.getAddedAnnotationInstances().stream().anyMatch(a -> a.annotationType() == type);
    }

    private static boolean hasAddedAnnotation(VaubanMethodConfig config, Class<? extends Annotation> type) {
        return config.getAddedAnnotations().contains(type)
                || config.getAddedAnnotationInfos().stream().anyMatch(a -> a.name().equals(type.getName()))
                || config.getAddedAnnotationInstances().stream().anyMatch(a -> a.annotationType() == type);
    }

    private static boolean hasAnnotation(VaubanMethodConfig config, Class<? extends Annotation> type) {
        var original = config.info().annotation(type);
        boolean removed = config.isAllAnnotationsRemoved()
                || (original != null && config.getRemovePredicates().stream().anyMatch(p -> p.test(original)));
        return hasAddedAnnotation(config, type) || (original != null && !removed);
    }

    private static String initializerMethodKey(VaubanMethodConfig config) {
        var method = config.info();
        return InjectionPointInfo.enhancedInitializerMethod(
                method.declaringClass().name(), method.name(),
                InjectionPointInfo.methodDescriptor(method.parameters().stream()
                        .map(parameter -> LangModelTypeMapper.toIndexType(parameter.type())).toList()));
    }

    private static String indexedSimpleName(String className) {
        int packageSeparator = className.lastIndexOf('.');
        return className.substring(packageSeparator + 1);
    }

    private static boolean isQualifierAnnotation(Class<? extends Annotation> ann) {
        return ann.isAnnotationPresent(jakarta.inject.Qualifier.class)
                || ann == jakarta.enterprise.inject.Default.class
                || ann == jakarta.enterprise.inject.Any.class
                || ann == jakarta.inject.Named.class;
    }

    private static boolean isQualifierAnnotationInfo(AnnotationInfo annInfo) {
        try {
            @SuppressWarnings("unchecked")
            var clazz = (Class<? extends Annotation>) DeploymentClasses.load(annInfo.name());
            return isQualifierAnnotation(clazz);
        } catch (ClassNotFoundException _) {
            // Unknown annotation: treat as qualifier to keep prior behaviour for cases
            // where the annotation is not on the runtime classpath.
            return true;
        }
    }

    /** Whether the configs of a class add an interceptor binding to it, to one of its methods or constructors. */
    static boolean addsInterceptorBinding(List<VaubanClassConfig> configs) {
        for (var config : configs) {
            if (addsBinding(config.getAddedAnnotations(), config.getAddedAnnotationInfos())) {
                return true;
            }
            for (var method : config.getMethodConfigs()) {
                if (addsBinding(method.getAddedAnnotations(), method.getAddedAnnotationInfos())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The interceptor bindings a config removes from its class, and the stereotypes, which may carry some. */
    private static Set<DotName> removedBindings(VaubanClassConfig config) {
        var removed = new LinkedHashSet<DotName>();
        for (var name : config.getRemovedAnnotations()) {
            if (isInterceptorBinding(name) || isAnnotatedWith(name, jakarta.enterprise.inject.Stereotype.class)) {
                removed.add(DotName.of(name));
            }
        }
        return removed;
    }

    /** Whether the configs of a class add to it an interceptor binding its subclasses inherit. */
    static boolean addsInheritedBinding(List<VaubanClassConfig> configs) {
        for (var config : configs) {
            for (var binding : addedBindings(config)) {
                if (isAnnotatedWith(binding.type().value(), java.lang.annotation.Inherited.class)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isAnnotatedWith(String type, Class<? extends Annotation> annotation) {
        try {
            return DeploymentClasses.load(type).isAnnotationPresent(annotation);
        } catch (ClassNotFoundException _) {
            return false;
        }
    }

    private static boolean addsBinding(Set<Class<? extends Annotation>> types, List<AnnotationInfo> infos) {
        return types.stream().anyMatch(EnhancementApplier::isInterceptorBindingAnnotation)
                || infos.stream().anyMatch(EnhancementApplier::isInterceptorBindingAnnotationInfo);
    }

    /** Whether {@code ann} is an interceptor binding, declared as one or made one by an extension in {@code @Discovery}. */
    private static boolean isInterceptorBindingAnnotation(Class<? extends Annotation> ann) {
        return ann.isAnnotationPresent(jakarta.interceptor.InterceptorBinding.class)
                || io.vidocq.jakartaee.vauban.core.container.VaubanBeanManager.isCustomInterceptorBinding(ann);
    }

    private static boolean isInterceptorBindingAnnotationInfo(AnnotationInfo annInfo) {
        return isInterceptorBinding(annInfo.name());
    }

    private static boolean isInterceptorBinding(String type) {
        try {
            @SuppressWarnings("unchecked")
            var clazz = (Class<? extends Annotation>) DeploymentClasses.load(type);
            return isInterceptorBindingAnnotation(clazz);
        } catch (ClassNotFoundException _) {
            // Unknown annotation on the runtime classpath: don't assume it is
            // an interceptor binding (the previous behaviour was to drop it).
            return false;
        }
    }

    /**
     * Every member kind kept: an enum, a class, a nested annotation or an array added by an extension
     * has to compare equal to the same annotation written in source (BUG-20260914-10).
     */
    private static QualifierInstance annotationInfoToQualifier(AnnotationInfo annInfo) {
        return QualifierInstance.from(LangModelAnnotations.toIndex(annInfo));
    }

    private static AnnotationInfo qualifierToAnnotationInfo(QualifierInstance q) {
        var members = new LinkedHashMap<String, AnnotationMember>();
        return new SimpleAnnotationInfo(q.annotationName().value(), members);
    }
}
