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

import io.vidocq.jakartaee.vauban.core.bean.discovery.PackageInfos;
import io.vidocq.jakartaee.vauban.core.bean.model.BeanDescriptor;
import io.vidocq.jakartaee.vauban.core.langmodel.IndexLookup;
import io.vidocq.jakartaee.vauban.core.langmodel.declarations.VaubanClassInfo;
import io.vidocq.jakartaee.vauban.indexer.VaubanIndex;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.FieldConfig;
import jakarta.enterprise.inject.build.compatible.spi.Messages;
import jakarta.enterprise.inject.build.compatible.spi.MethodConfig;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.getDeclaredMethodsSafe;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.instantiateBce;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.makeAccessibleSafe;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.phaseError;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.unwrapped;

/**
 * The {@code @Enhancement} phase of the build compatible extensions, CDI 4.1 chapter 28: which classes each method is
 * called on, and what it did to them.
 */
final class BceEnhancementPhase {

    private BceEnhancementPhase() {
        // Static phase, nothing to instantiate.
    }

    /**
     * The {@code @Enhancement} phase alone, for the extension classes {@code bceClasses}: the body of
     * {@link BceProcessor#processEnhancementOnly(List, List, VaubanIndex, ClassLoader, Map, Map)}, which documents it.
     */
    static Map<DotName, List<VaubanClassConfig>> only(
            List<Class<?>> bceClasses,
            List<Class<?>> archiveClasses,
            VaubanIndex index,
            ClassLoader classLoader,
            Map<Class<?>, Object> instances,
            Map<Class<?>, List<Class<?>>> startWork) {
        var lookup = new IndexLookup(index);
        var modifications = new HashMap<DotName, List<VaubanClassConfig>>();
        var failures = new PhaseFailures();
        var archiveTypes = typesOf(archiveClasses);
        failOnInvalidEnhancementMethods(bceClasses);

        for (var bceClass : bceClasses) {
            try {
                ExtensionAsks.<Exception>of(bceClass, () -> {
                    var known = instances.get(bceClass);
                    var bce = known != null ? known : instantiateBce(bceClass);
                    var types = new LinkedHashSet<>(archiveTypes);
                    types.addAll(startWork.getOrDefault(bceClass, List.of()));
                    processEnhancement(bce, bceClass, List.of(), List.copyOf(types), lookup, classLoader,
                            new EnhancementSink(failures, modifications));
                });
            } catch (Exception e) {
                failedToBuild(bceClass, e, failures);
            }
        }

        failures.failOnErrors();
        return modifications;
    }

    /**
     * The {@code @Enhancement} calls of the pairs {@code replayPairs}: the body of
     * {@link BceProcessor#replayEnhancementForTargets}, which documents it.
     */
    static Map<DotName, List<VaubanClassConfig>> replay(
            List<Map.Entry<Class<?>, Class<?>>> replayPairs,
            VaubanIndex index) {
        var lookup = new IndexLookup(index);
        var modifications = new HashMap<DotName, List<VaubanClassConfig>>();
        var sink = new EnhancementSink(new PhaseFailures(), modifications);
        failOnInvalidEnhancementMethods(replayPairs.stream().<Class<?>>map(Map.Entry::getKey).distinct().toList());

        for (var pair : replayPairs) {
            var bceClass = pair.getKey();
            var targetName = DotName.of(pair.getValue().getName());
            try {
                ExtensionAsks.<Exception>of(bceClass, () -> {
                    var bce = instantiateBce(bceClass);
                    for (var method : getDeclaredMethodsSafe(bceClass)) {
                        if (method.getAnnotation(Enhancement.class) == null) continue;
                        makeAccessibleSafe(method);
                        var paramKind = detectEnhancementParamKind(method);
                        invokeEnhancement(method, bce, paramKind, targetName, lookup, sink);
                    }
                });
            } catch (Exception e) {
                failedToBuild(bceClass, e, sink.failures());
            }
        }

        sink.failures().failOnErrors();
        return modifications;
    }

    /**
     * Throws the failure of the {@code @Enhancement} methods of {@code bceClasses} whose parameters the phase does not
     * support, before any of them is called, as the full cycle does (BUG-20261118-22): a {@code DefinitionException}
     * for a method without its one target, a {@code DeploymentException} for a parameter of a type the phase does not
     * list (BUG-20261118-58).
     */
    private static void failOnInvalidEnhancementMethods(List<Class<?>> bceClasses) {
        var failures = new PhaseFailures();
        for (var bceClass : bceClasses) {
            ExtensionMethodValidator.validateEnhancementMethods(bceClass, failures.definitionErrors(),
                    failures.deploymentErrors());
        }
        failures.failOnErrors();
    }

    /**
     * Records what an extension threw outside its methods, where {@code processEnhancement} records what they threw:
     * a constructor that fails is a failure of the phase too (BUG-20261118-05), a definition error
     * (BUG-20261118-57).
     */
    private static void failedToBuild(Class<?> bceClass, Exception e, PhaseFailures failures) {
        var cause = unwrapped(e);
        failures.thrown("@Enhancement of " + bceClass.getName() + " failed: " + cause, cause);
    }

    private enum EnhancementParamKind {
        CLASS_CONFIG, FIELD_CONFIG, METHOD_CONFIG, CLASS_INFO, FIELD_INFO, METHOD_INFO
    }

    private static EnhancementParamKind detectEnhancementParamKind(Method method) {
        for (var param : method.getParameterTypes()) {
            if (ClassConfig.class.isAssignableFrom(param)) return EnhancementParamKind.CLASS_CONFIG;
            if (FieldConfig.class.isAssignableFrom(param)) return EnhancementParamKind.FIELD_CONFIG;
            if (MethodConfig.class.isAssignableFrom(param)) return EnhancementParamKind.METHOD_CONFIG;
            if (jakarta.enterprise.lang.model.declarations.ClassInfo.class.isAssignableFrom(param))
                return EnhancementParamKind.CLASS_INFO;
            if (jakarta.enterprise.lang.model.declarations.FieldInfo.class.isAssignableFrom(param))
                return EnhancementParamKind.FIELD_INFO;
            if (jakarta.enterprise.lang.model.declarations.MethodInfo.class.isAssignableFrom(param))
                return EnhancementParamKind.METHOD_INFO;
        }
        return EnhancementParamKind.CLASS_CONFIG; // fallback
    }

    @SuppressWarnings({"java:S3011", "java:S135", "java:S107", "java:S3776"}) // CDI spec requires reflective access; BCE processing requires multiple contextual parameters; the container logic of the phases has inherent complexity
    static void processEnhancement(Object bce, Class<?> bceClass,
                                           List<BeanDescriptor> beans,
                                           List<Class<?>> archiveClasses,
                                           IndexLookup lookup, ClassLoader classLoader,
                                           EnhancementSink sink) {
        for (var method : getDeclaredMethodsSafe(bceClass)) {
            var enhancement = method.getAnnotation(Enhancement.class);
            if (enhancement == null) continue;

            makeAccessibleSafe(method);
            var paramKind = detectEnhancementParamKind(method);

            var withAnnotations = enhancement.withAnnotations();
            var processedClasses = new java.util.HashSet<DotName>();

            // First try beans (normal CDI path)
            for (var bean : beans) {
                if (!BceTypeMatcher.matchesTypes(enhancement.types(), bean, classLoader)) continue;
                if (!BceTypeMatcher.matchesAnnotations(withAnnotations, bean.beanClass(), classLoader)) continue;
                processedClasses.add(bean.beanClass());
                invokeEnhancement(method, bce, paramKind, bean.beanClass(), lookup, sink);
            }

            // Also check archive classes for non-bean classes (e.g. added via ScannedClasses)
            if (archiveClasses != null) {
                for (var archiveClass : archiveClasses) {
                    var className = DotName.of(archiveClass.getName());
                    if (processedClasses.contains(className)) continue;
                    if (!BceTypeMatcher.matchesClass(enhancement.types(), enhancement.withSubtypes(), archiveClass)) continue;
                    if (!BceTypeMatcher.matchesAnnotations(withAnnotations, archiveClass)) continue;
                    processedClasses.add(className);
                    invokeEnhancement(method, bce, paramKind, className, lookup, sink);
                }
            }

            // Third path: index-based matching for classes not loadable via ClassLoader
            // (e.g. classes being compiled in APT that are in the index but not on the classpath)
            if (lookup.index() != null) {
                var withAnnotationNames = new java.util.HashSet<DotName>();
                for (var ann : withAnnotations) {
                    withAnnotationNames.add(DotName.of(ann.getName()));
                }
                boolean isObjectWildcard = enhancement.types().length == 1
                        && enhancement.types()[0] == Object.class;

                for (var classInfo : knownTypes(lookup.index())) {
                    if (processedClasses.contains(classInfo.name())) continue;
                    // Type matching: Object.class wildcard matches everything
                    if (!isObjectWildcard && !BceTypeMatcher.matchesClassByIndex(enhancement.types(),
                            enhancement.withSubtypes(), classInfo, lookup, classLoader)) continue;
                    // Annotation matching via index
                    if (!withAnnotationNames.isEmpty()
                            && !BceTypeMatcher.matchesAnnotationsByIndex(withAnnotationNames, classInfo)) continue;
                    processedClasses.add(classInfo.name());
                    invokeEnhancement(method, bce, paramKind, classInfo.name(), lookup, sink);
                }
            }
        }
    }

    /**
     * The classes of an archive an extension sees as types: all but the {@code package-info} classes, which only carry
     * the annotations of their package (BUG-20261117-01).
     */
    static List<Class<?>> typesOf(List<Class<?>> archiveClasses) {
        return archiveClasses == null ? List.of() : archiveClasses.stream()
                .filter(archiveClass -> !PackageInfos.isPackageInfo(archiveClass.getName()))
                .toList();
    }

    /** The classes of {@code index} an extension sees as types: all but the {@code package-info} classes. */
    private static List<io.vidocq.jakartaee.vauban.indexer.model.ClassInfo> knownTypes(VaubanIndex index) {
        return index.getKnownClasses().stream()
                .filter(classInfo -> !PackageInfos.isPackageInfo(classInfo.name().value()))
                .toList();
    }

    /**
     * Where the {@code @Enhancement} invocations of one phase report: their failures, the modifications keyed by the
     * class they modify, and the names of the classes they were called on.
     */
    record EnhancementSink(PhaseFailures failures, Map<DotName, List<VaubanClassConfig>> modifications,
                                   Set<String> seen) {

        EnhancementSink(PhaseFailures failures, Map<DotName, List<VaubanClassConfig>> modifications) {
            this(failures, modifications, new HashSet<>());
        }
    }

    @SuppressWarnings("java:S3776") // The container logic of the phases has inherent complexity: one case for each kind of target
    private static void invokeEnhancement(Method method, Object bce, EnhancementParamKind paramKind,
                                           DotName className, IndexLookup lookup, EnhancementSink sink) {
        var modifications = sink.modifications();
        // A class an extension left work for the start on may be no bean class, which the index does not hold: the
        // language model reads its class file, and a freeze notes it (BUG-20261205-72)
        var indexClass = lookup.find(className).orElse(null);
        if (indexClass == null) return;
        sink.seen().add(className.value());
        var vaubanClassInfo = new VaubanClassInfo(indexClass, lookup);
        // The Messages and Types the Javadoc of @Enhancement lists: they were null (BUG-20261118-23).
        var services = new PhaseServices(new VaubanMessages(), new VaubanTypes(lookup));
        try {
            switch (paramKind) {
                case CLASS_CONFIG -> {
                    var classConfig = new VaubanClassConfig(vaubanClassInfo);
                    classConfig.setSourceBce(bce.getClass());
                    invokeWithArg(method, bce, services, ClassConfig.class, classConfig);
                    if (classConfig.isModified()) {
                        modifications.computeIfAbsent(className, k -> new ArrayList<>()).add(classConfig);
                    }
                }
                case CLASS_INFO -> invokeWithArg(method, bce, services,
                        jakarta.enterprise.lang.model.declarations.ClassInfo.class, vaubanClassInfo);
                case METHOD_CONFIG -> {
                    var classConfig = new VaubanClassConfig(vaubanClassInfo);
                    classConfig.setSourceBce(bce.getClass());
                    // The methods it declares: @Enhancement is called "for each constructor or method that is declared
                    // on each discovered type", where ClassConfig.methods() includes inherited ones (BUG-20261118-48)
                    for (var mc : classConfig.configurableMethods()) {
                        invokeWithArg(method, bce, services, MethodConfig.class, mc);
                    }
                    if (classConfig.isModified()) {
                        modifications.computeIfAbsent(className, k -> new ArrayList<>()).add(classConfig);
                    }
                }
                case METHOD_INFO -> {
                    for (var mi : vaubanClassInfo.configurableMethods()) {
                        invokeWithArg(method, bce, services,
                                jakarta.enterprise.lang.model.declarations.MethodInfo.class, mi);
                    }
                }
                case FIELD_CONFIG -> {
                    var classConfig = new VaubanClassConfig(vaubanClassInfo);
                    classConfig.setSourceBce(bce.getClass());
                    for (var fc : classConfig.configurableFields()) {
                        invokeWithArg(method, bce, services, FieldConfig.class, fc);
                    }
                    if (classConfig.isModified()) {
                        modifications.computeIfAbsent(className, k -> new ArrayList<>()).add(classConfig);
                    }
                }
                case FIELD_INFO -> {
                    for (var fi : vaubanClassInfo.configurableFields()) {
                        invokeWithArg(method, bce, services,
                                jakarta.enterprise.lang.model.declarations.FieldInfo.class, fi);
                    }
                }
            }
        } catch (Exception e) {
            var unwrapped = unwrapped(e);
            sink.failures().thrown(phaseError("@Enhancement", method, unwrapped), unwrapped);
        }
        sink.failures().reported(services.messages());
    }

    /** The {@code Messages} and {@code Types} an {@code @Enhancement} method may declare besides its target. */
    private record PhaseServices(VaubanMessages messages, VaubanTypes types) {
    }

    @SuppressWarnings("java:S112") // CDI spec: container exceptions propagate as RuntimeException
    private static void invokeWithArg(Method method, Object bce, PhaseServices services, Class<?> targetType,
                                      Object arg) throws Exception {
        var params = method.getParameters();
        var args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            var paramType = params[i].getType();
            if (Messages.class.isAssignableFrom(paramType)) {
                args[i] = services.messages();
            } else if (jakarta.enterprise.inject.build.compatible.spi.Types.class.isAssignableFrom(paramType)) {
                args[i] = services.types();
            } else if (targetType.isAssignableFrom(paramType) || paramType.isAssignableFrom(targetType)) {
                args[i] = arg;
            }
        }
        method.invoke(bce, args);
    }
}
