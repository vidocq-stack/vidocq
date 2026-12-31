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
import io.vidocq.jakartaee.vauban.core.extensions.BceProcessor.Enhanced;
import io.vidocq.jakartaee.vauban.core.extensions.BceProcessor.InvokerLookups;
import io.vidocq.jakartaee.vauban.core.extensions.BceProcessor.RegisteredQualifiers;
import io.vidocq.jakartaee.vauban.core.extensions.BceProcessor.Result;
import io.vidocq.jakartaee.vauban.core.langmodel.IndexLookup;
import io.vidocq.jakartaee.vauban.indexer.VaubanIndex;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.instantiateBce;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.unwrapped;

/**
 * The phases of the build compatible extensions after {@code @Discovery}, run in the order CDI 4.1 chapter 28 gives:
 * each one for every extension before the next starts.
 */
final class BceCycle {

    private BceCycle() {
        // Static phase, nothing to instantiate.
    }

    /**
     * The phases after {@code @Discovery}: the body of {@link BceProcessor#process}, which documents it.
     */
    @SuppressWarnings({"java:S107", "java:S3776"}) // CDI BCE processing requires multiple contextual parameters; the container logic of the phases has inherent complexity
    static Result run(List<Class<?>> bceClasses,
                      List<BeanDescriptor> beans,
                      List<io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor> observers,
                      List<io.vidocq.jakartaee.vauban.core.bean.model.InterceptorDescriptor> interceptors,
                      VaubanIndex index,
                      ClassLoader classLoader,
                      Map<Class<?>, Object> bceInstances,
                      List<Class<?>> allArchiveClasses,
                      java.util.function.Function<DotName, BeanDescriptor> managedBean,
                      RegisteredQualifiers qualifiers,
                      boolean deferLookups,
                      Enhanced enhanced) {
        var lookup = new IndexLookup(index);
        var failures = new PhaseFailures();
        var definitionErrors = failures.definitionErrors();
        var deploymentErrors = failures.deploymentErrors();
        var allSyntheticBeans = new ArrayList<VaubanSyntheticBeanBuilder<?>>();
        var allSyntheticObservers = new ArrayList<VaubanSyntheticObserverBuilder<?>>();
        var allEnhancementMods = new HashMap<io.vidocq.jakartaee.vauban.indexer.model.DotName, List<VaubanClassConfig>>();
        var startWork = new TreeMap<String, Set<String>>();

        for (var bceClass : bceClasses) {
            // Validate method signatures before processing
            ExtensionMethodValidator.validateExtensionMethods(bceClass, definitionErrors, deploymentErrors);
        }
        if (!definitionErrors.isEmpty() || !deploymentErrors.isEmpty()) {
            return result(failures, allSyntheticBeans, allSyntheticObservers, allEnhancementMods,
                    InvokerLookups.NONE, startWork);
        }

        // Reuse the instances of the Discovery phase to keep the state an extension builds across phases.
        // An extension that fails in one phase takes no part in the next ones.
        var extensions = new LinkedHashMap<Class<?>, Object>();
        for (var bceClass : bceClasses) {
            runPhase(bceClass, failures::thrown, () -> {
                var bce = bceInstances != null ? bceInstances.get(bceClass) : null;
                extensions.put(bceClass, bce != null ? bce : instantiateBce(bceClass));
            });
        }
        var archiveTypes = BceEnhancementPhase.typesOf(allArchiveClasses);

        // Phase: @Enhancement — iterates over beans, fallback to archive classes if none match
        runPhase(extensions, failures::thrown, (bceClass, bce) -> {
            if (!enhanced.extensions().contains(bceClass)) {
                var seen = new TreeSet<String>();
                if (ExtensionAsks.askedIn(bceClass, () -> BceEnhancementPhase.processEnhancement(bce, bceClass, beans, archiveTypes,
                        lookup, classLoader, new BceEnhancementPhase.EnhancementSink(failures, allEnhancementMods, seen)))) {
                    startWork.put(bceClass.getName(), seen);
                }
            }
        });

        // The later phases read the classes as @Enhancement left them: the processor's language model did not show
        // the annotations it added, which the container's did through the index it enriched (BUG-20261117-10)
        var phaseModifications = merged(enhanced.modifications(), allEnhancementMods);
        var enhancedLookup = phaseModifications.isEmpty() ? lookup
                : new IndexLookup(EnhancedClasses.of(index, phaseModifications));
        var types = new VaubanTypes(enhancedLookup);

        // Phase: @Registration — on the beans as Enhancement left them, the classes it made beans included
        // (BUG-20261008-03)
        var enhancedBeans = EnhancedBeans.beansAfterEnhancement(beans, allEnhancementMods, managedBean);
        var registered = InheritedInjectionPoints.withInheritedInjectionPoints(enhancedBeans, enhancedLookup.index(), phaseModifications,
                qualifiers);
        var invokers = new ArrayList<VaubanInvokerFactory>();
        var registrationContext = new BceRegistrationPhase.RegistrationContext(enhancedLookup, classLoader, types,
                EnhancedClasses.inheritedParameters(enhancedLookup.index(), phaseModifications));
        runPhase(extensions, failures::thrown, (bceClass, bce) ->
                BceRegistrationPhase.run(bce, bceClass, registered, observers,
                        BceRegistrationPhase.interceptorsAsBeans(interceptors, managedBean), registrationContext, failures,
                        invokers));

        // Phase: @Synthesis
        runPhase(extensions, failures::thrown, (bceClass, bce) -> {
            var synthesisResult = BceSynthesisPhase.run(bce, bceClass, types, failures);
            synthesisResult.beans().forEach(bean -> bean.setSourceExtension(bceClass));
            synthesisResult.observers().forEach(observer -> observer.setSourceExtension(bceClass));
            allSyntheticBeans.addAll(synthesisResult.beans());
            allSyntheticObservers.addAll(synthesisResult.observers());
        });

        // The looked-up beans of the invokers built, identified among every bean, the synthetic ones included: they
        // were checked in @Registration, before @Synthesis added any (BUG-20261117-39)
        var invokerLookups = new InvokerLookups(invokers, enhancedLookup.index(), classLoader, qualifiers);
        if (!deferLookups) {
            deploymentErrors.addAll(invokerLookups.errors(withSyntheticBeans(enhancedBeans, allSyntheticBeans)));
        }

        // Phase: @Validation
        runPhase(extensions, failures::deploymentProblem, (bceClass, bce) ->
                BceValidationPhase.run(bce, bceClass, types, failures));

        return result(failures, allSyntheticBeans, allSyntheticObservers, allEnhancementMods,
                deferLookups ? invokerLookups : InvokerLookups.NONE, startWork);
    }

    private static Result result(PhaseFailures failures, List<VaubanSyntheticBeanBuilder<?>> syntheticBeans,
                                 List<VaubanSyntheticObserverBuilder<?>> syntheticObservers,
                                 Map<DotName, List<VaubanClassConfig>> enhancementModifications,
                                 InvokerLookups invokerLookups, Map<String, Set<String>> startWork) {
        return new Result(syntheticBeans, syntheticObservers, failures.definitionErrors(),
                failures.definitionErrorCauses(), failures.deploymentErrors(), enhancementModifications,
                failures.deploymentErrorCauses(), invokerLookups, startWork);
    }

    /** The modifications of {@code first}, then those of {@code second}, by class. */
    private static Map<DotName, List<VaubanClassConfig>> merged(Map<DotName, List<VaubanClassConfig>> first,
                                                               Map<DotName, List<VaubanClassConfig>> second) {
        var merged = new HashMap<DotName, List<VaubanClassConfig>>();
        first.forEach((name, configs) -> merged.computeIfAbsent(name, _ -> new ArrayList<>()).addAll(configs));
        second.forEach((name, configs) -> merged.computeIfAbsent(name, _ -> new ArrayList<>()).addAll(configs));
        return merged;
    }

    /**
     * One phase of every extension still taking part, in their order; {@code failed} records what escapes a step, as
     * {@link PhaseFailures} maps the phase's exceptions.
     */
    private static void runPhase(Map<Class<?>, Object> extensions, BiConsumer<String, Throwable> failed,
                                 PhaseStep step) {
        for (var it = extensions.entrySet().iterator(); it.hasNext(); ) {
            var extension = it.next();
            if (!runPhase(extension.getKey(), failed, () -> step.run(extension.getKey(), extension.getValue()))) {
                it.remove();
            }
        }
    }

    private static boolean runPhase(Class<?> bceClass, BiConsumer<String, Throwable> failed, PhaseAction action) {
        try {
            ExtensionAsks.of(bceClass, action::run);
            return true;
        } catch (Exception e) {
            // What the constructor threw, not its reflective wrapper (BUG-20261118-57)
            var cause = unwrapped(e);
            failed.accept("BCE processing failed for " + bceClass.getName() + ": "
                    + java.util.Objects.requireNonNullElse(cause.getMessage(), cause.getClass().getName()), cause);
            return false;
        }
    }

    @FunctionalInterface
    private interface PhaseStep {
        void run(Class<?> bceClass, Object bce) throws ReflectiveOperationException;
    }

    @FunctionalInterface
    private interface PhaseAction {
        void run() throws ReflectiveOperationException;
    }

    /** {@code beans} followed by the descriptors of the synthetic beans {@code @Synthesis} added. */
    private static List<BeanDescriptor> withSyntheticBeans(List<BeanDescriptor> beans,
                                                           List<VaubanSyntheticBeanBuilder<?>> syntheticBeans) {
        var all = new ArrayList<>(beans);
        for (var syntheticBean : syntheticBeans) {
            all.add(SyntheticBeanConverter.toBeanDescriptor(syntheticBean, all.size()));
        }
        return all;
    }
}
