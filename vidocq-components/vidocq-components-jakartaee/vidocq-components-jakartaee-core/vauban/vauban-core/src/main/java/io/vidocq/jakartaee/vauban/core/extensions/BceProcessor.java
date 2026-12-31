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
import io.vidocq.jakartaee.vauban.core.bean.model.InterceptorDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import io.vidocq.jakartaee.vauban.core.bean.model.ScopeInfo;
import io.vidocq.jakartaee.vauban.core.langmodel.IndexLookup;
import io.vidocq.jakartaee.vauban.indexer.VaubanIndex;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Processes Build Compatible Extensions (BCE) — CDI 4.1 spec chapter 28.
 * Handles @Enhancement, @Registration, and @Synthesis phases.
 *
 * <p>The public entry point of the phases, which the classes {@code Bce*Phase} and {@link BceCycle} run, one for each
 * phase of the chapter.</p>
 */
public final class BceProcessor {

    /**
     * Runs only the {@code @Enhancement} phase of the BCE lifecycle for the given classes.
     * Used at runtime for beans loaded from JARs that were not pre-processed at compile time
     * (no {@code META-INF/vauban-bce-processed} marker).
     *
     * @param bceClasses     BCE extension classes (must already be instantiated or instantiable)
     * @param archiveClasses non-bean classes to enhance (e.g. {@code @Path} without scope)
     * @param index          the current VaubanIndex
     * @param classLoader    ClassLoader for type resolution
     * @return enhancement modifications keyed by class DotName
     * @throws jakarta.enterprise.inject.spi.DefinitionException when an {@code @Enhancement} method lacks its one
     *         target parameter, reported before any call (BUG-20261118-22)
     * @throws jakarta.enterprise.inject.spi.DefinitionException when an extension threw, at start as under
     *         {@code vauban:generate} (BUG-20261118-05, BUG-20261118-57)
     * @throws jakarta.enterprise.inject.spi.DeploymentException when an extension reported an error through
     *         {@code Messages}, or an {@code @Enhancement} method has a parameter of an unsupported type, reported
     *         before any call (BUG-20261118-58)
     */
    public static Map<DotName, List<VaubanClassConfig>> processEnhancementOnly(
            List<Class<?>> bceClasses,
            List<Class<?>> archiveClasses,
            VaubanIndex index,
            ClassLoader classLoader) {
        return processEnhancementOnly(bceClasses, archiveClasses, index, classLoader, Map.of());
    }

    /**
     * {@link #processEnhancementOnly(List, List, VaubanIndex, ClassLoader)}, an extension called on the instance
     * {@code instances} holds for its class, the one its {@code @Discovery} ran on, so that it keeps one state across
     * the phases; on an instance of its own when there is none.
     */
    public static Map<DotName, List<VaubanClassConfig>> processEnhancementOnly(
            List<Class<?>> bceClasses,
            List<Class<?>> archiveClasses,
            VaubanIndex index,
            ClassLoader classLoader,
            Map<Class<?>, Object> instances) {
        return processEnhancementOnly(bceClasses, archiveClasses, index, classLoader, instances, Map.of());
    }

    /**
     * {@link #processEnhancementOnly(List, List, VaubanIndex, ClassLoader, Map)}, an extension called on the classes
     * {@code startWork} holds for it too: those it saw at compile, where it left work for the start
     * (BUG-20261205-72).
     */
    public static Map<DotName, List<VaubanClassConfig>> processEnhancementOnly(
            List<Class<?>> bceClasses,
            List<Class<?>> archiveClasses,
            VaubanIndex index,
            ClassLoader classLoader,
            Map<Class<?>, Object> instances,
            Map<Class<?>, List<Class<?>>> startWork) {
        return BceEnhancementPhase.only(bceClasses, archiveClasses, index, classLoader, instances, startWork);
    }

    /**
     * Replay {@code @Enhancement} for a precise list of (BCE, target) pairs.
     * Used at runtime to rejoin BCE-applied modifications declared in
     * {@code META-INF/vauban-bce-runtime.list} for pre-processed JARs whose
     * bytecode has NOT been rewritten (the APT only inscribes the marker).
     *
     * <p>Bypasses all class/annotation matching: the APT has already determined
     * which classes match. Each (bce, target) pair is invoked directly.
     *
     * @param replayPairs ordered list of (bceClass, targetClass) pairs
     * @param index       current VaubanIndex (must contain {@code targetClass})
     * @return enhancement modifications keyed by target DotName
     * @throws jakarta.enterprise.inject.spi.DefinitionException when an {@code @Enhancement} method lacks its one
     *         target parameter, reported before any call (BUG-20261118-22)
     * @throws jakarta.enterprise.inject.spi.DefinitionException when an extension threw (BUG-20261118-05,
     *         BUG-20261118-57)
     * @throws jakarta.enterprise.inject.spi.DeploymentException when an extension reported an error through
     *         {@code Messages}, or an {@code @Enhancement} method has a parameter of an unsupported type, reported
     *         before any call (BUG-20261118-58)
     */
    public static Map<DotName, List<VaubanClassConfig>> replayEnhancementForTargets(
            List<Map.Entry<Class<?>, Class<?>>> replayPairs,
            VaubanIndex index) {
        return BceEnhancementPhase.replay(replayPairs, index);
    }

    /**
     * Result of BCE processing: synthetic bean definitions and collected errors.
     */
    public record Result(
            List<VaubanSyntheticBeanBuilder<?>> syntheticBeans,
            List<VaubanSyntheticObserverBuilder<?>> syntheticObservers,
            List<String> definitionErrors,
            /*
             * The exceptions behind definitionErrors: what an @Enhancement, a @Registration or a @Synthesis method
             * threw (BUG-20261118-57).
             */
            List<Throwable> definitionErrorCauses,
            List<String> deploymentErrors,
            Map<io.vidocq.jakartaee.vauban.indexer.model.DotName, List<VaubanClassConfig>> enhancementModifications,
            /*
             * Typed exceptions behind deploymentErrors (VAU-BCE-003): specs define the
             * exception a failed deployment must surface (e.g. MP Fault Tolerance's
             * FaultToleranceDefinitionException) and TCKs assert it through the
             * DeploymentException cause chain — the flattened messages alone lose it.
             */
            List<Throwable> deploymentErrorCauses,
            /*
             * The invokers whose argument lookups the caller checks, once it holds every bean of the deployment
             * (BUG-20261117-45); none when process checked them itself.
             */
            InvokerLookups invokerLookups,
            /*
             * By name, the extensions that asked whether they run at build time in @Enhancement, with the names of the
             * classes their @Enhancement methods were called on: the start runs them on those again (BUG-20261205-72).
             */
            Map<String, Set<String>> startWork
    ) {}

    /**
     * The invokers the extensions built, and what their argument lookups are checked with. A start checks them once it
     * registered the synthetic beans of the frozen extensions and of the archives the processor processed: CDI 4.1,
     * "Configuring lookups", identifies a looked-up bean among every bean of the deployment, and a lookup only one of
     * those satisfies was refused (BUG-20261117-45).
     */
    public record InvokerLookups(List<VaubanInvokerFactory> factories, VaubanIndex index, ClassLoader classLoader,
                                 RegisteredQualifiers qualifiers) {

        static final InvokerLookups NONE = new InvokerLookups(List.of(), null, null, RegisteredQualifiers.NONE);

        public InvokerLookups {
            factories = List.copyOf(factories);
        }

        /** The unsatisfied and ambiguous argument lookups, each bean identified among {@code allBeans}. */
        public List<String> errors(List<BeanDescriptor> allBeans) {
            var errors = new ArrayList<String>();
            ExtensionMethodValidator.validateInvokerLookups(factories, allBeans, index, classLoader, qualifiers,
                    errors);
            return errors;
        }
    }

    /**
     * What {@code @Discovery} did. {@code definitionErrors} and their causes are the exceptions its methods threw: a
     * definition error, as CDI 4.1 treats an exception of a {@code BeforeBeanDiscovery} or an
     * {@code AfterTypeDiscovery} observer, the portable events of the same phase (BUG-20261118-04), except a
     * {@code DeploymentException}, which joins the deployment problems (BUG-20261118-57).
     * {@code deploymentErrors} are those its methods reported through {@code Messages}: a deployment problem, as the
     * Javadoc of {@code Messages} says (BUG-20261118-22); and its parameters of a type the phase does not list, as the
     * Javadoc of {@code BuildCompatibleExtension} says (BUG-20261118-58).
     */
    public record DiscoveryResult(
            VaubanMetaAnnotations metaAnnotations,
            VaubanScannedClasses scannedClasses,
            Map<Class<?>, Object> bceInstances,
            List<String> definitionErrors,
            List<Throwable> definitionErrorCauses,
            List<String> deploymentErrors,
            /* The exceptions its methods reported through Messages (BUG-20261118-59). */
            List<Throwable> deploymentErrorCauses
    ) {}

    public static DiscoveryResult processDiscovery(List<Class<?>> bceClasses, IndexLookup lookup) {
        return BceDiscoveryPhase.run(bceClasses, lookup);
    }

    /**
     * Process all BCE classes through their lifecycle phases.
     * Reuses instances from Discovery to maintain state across phases.
     */
    public static Result process(List<Class<?>> bceClasses,
                                 List<BeanDescriptor> beans,
                                 VaubanIndex index,
                                 ClassLoader classLoader,
                                 Map<Class<?>, Object> bceInstances,
                                 List<Class<?>> allArchiveClasses) {
        return process(bceClasses, beans, List.of(), List.of(), index, classLoader, bceInstances, allArchiveClasses,
                _ -> null, RegisteredQualifiers.NONE, false);
    }

    /**
     * Runs the phases after {@code @Discovery}, each one for every extension before the next phase
     * starts, as CDI 4.1 requires: an extension's {@code @Registration} must see what every
     * {@code @Enhancement} did, whichever extension did it.
     *
     * @param managedBean the managed bean a class of the index would be, or {@code null} when it
     *                    cannot be one; it makes a bean of a class an {@code @Enhancement} gave a scope
     *                    (see {@link #beansAfterEnhancement})
     * @param qualifiers  the qualifiers the extensions registered, which the check of the invokers' lookups
     *                    applies as the container does
     * @param deferLookups whether the caller checks the invokers' lookups, through {@link Result#invokerLookups()},
     *                    once it holds the synthetic beans of other extensions too: a start, which registers those of
     *                    the frozen extensions and of the processed archives after (BUG-20261117-45)
     */
    @SuppressWarnings("java:S107") // CDI BCE processing requires multiple contextual parameters
    public static Result process(List<Class<?>> bceClasses,
                                 List<BeanDescriptor> beans,
                                 List<io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor> observers,
                                 List<io.vidocq.jakartaee.vauban.core.bean.model.InterceptorDescriptor> interceptors,
                                 VaubanIndex index,
                                 ClassLoader classLoader,
                                 Map<Class<?>, Object> bceInstances,
                                 List<Class<?>> allArchiveClasses,
                                 java.util.function.Function<DotName, BeanDescriptor> managedBean,
                                 RegisteredQualifiers qualifiers,
                                 boolean deferLookups) {
        return process(bceClasses, beans, observers, interceptors, index, classLoader, bceInstances,
                allArchiveClasses, managedBean, qualifiers, deferLookups, Enhanced.NONE);
    }

    /**
     * What the container's {@code @Enhancement} pass did before it discovered the beans: the extensions it ran, and
     * the modifications it collected, those of the frozen extensions included.
     *
     * @param extensions    the extensions whose {@code @Enhancement} methods ran: {@code process} does not call them
     *                      again (BUG-20261117-08)
     * @param modifications what that pass, the replay and the frozen record added: the phases after
     *                      {@code @Enhancement} read the classes with them, members included (BUG-20261118-42)
     */
    public record Enhanced(Set<Class<?>> extensions, Map<DotName, List<VaubanClassConfig>> modifications) {

        public static final Enhanced NONE = new Enhanced(Set.of(), Map.of());

        public Enhanced {
            extensions = Set.copyOf(extensions);
            modifications = Map.copyOf(modifications);
        }
    }

    /**
     * {@link #process(List, List, List, List, VaubanIndex, ClassLoader, Map, List, java.util.function.Function,
     * RegisteredQualifiers, boolean)}, after the container's own {@code @Enhancement} pass, {@code enhanced}: it calls
     * no {@code @Enhancement} method of the extensions that pass ran, as CDI 4.1 calls each once for each type it
     * matches, where it called them a second time (BUG-20261117-08); and its later phases read the classes with what
     * that pass added.
     */
    @SuppressWarnings("java:S107") // CDI BCE processing requires multiple contextual parameters
    public static Result process(List<Class<?>> bceClasses,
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
        return BceCycle.run(bceClasses, beans, observers, interceptors, index, classLoader, bceInstances,
                allArchiveClasses, managedBean, qualifiers, deferLookups, enhanced);
    }

    /**
     * The beans once the {@code @Enhancement} modifications apply: the existing beans modified, plus a
     * bean for each class that was none and gained a scope.
     *
     * @param managedBean the managed bean a class of the index would be, or {@code null}
     */
    public static List<BeanDescriptor> beansAfterEnhancement(
            List<BeanDescriptor> beans,
            Map<DotName, List<VaubanClassConfig>> modifications,
            java.util.function.Function<DotName, BeanDescriptor> managedBean) {
        return EnhancedBeans.beansAfterEnhancement(beans, modifications, managedBean);
    }

    /**
     * The classes the {@code @Enhancement} modifications give an interceptor binding, on the class, a method or a
     * constructor. The build generates their {@code $$Intercepted} subclass as it does for a binding the source
     * declares: deciding from the source alone left them to the container, which defined the subclass at start
     * (BUG-20261113-13). A class of {@code index} that inherits an {@code @Inherited} one added to a superclass is
     * bound too (BUG-20261205-74).
     */
    public static Set<DotName> boundByEnhancement(Map<DotName, List<VaubanClassConfig>> modifications,
            VaubanIndex index) {
        return EnhancedBeans.boundByEnhancement(modifications, index);
    }

    /** The scope an {@code @Enhancement} added to a class, or {@code null} when it added none. */
    public static ScopeInfo enhancedScope(List<VaubanClassConfig> configs) {
        return EnhancedBeans.enhancedScope(configs);
    }

    /**
     * The scope an extension hands over through the Build Compatible Extensions API, as an annotation class: a scope
     * of an extension (such as {@code jakarta.transaction.TransactionScoped}) keeps its name and its normality, read
     * from its {@code @NormalScope} or {@code @Scope} meta-annotation (BUG-20261113-01); {@code null} when the
     * annotation is no scope.
     */
    public static ScopeInfo scopeOf(Class<? extends Annotation> ann) {
        return EnhancedBeans.scopeOf(ann);
    }

    /**
     * The qualifiers extensions registered with {@code MetaAnnotations.addQualifier}, and the members of qualifiers
     * they made non-binding (annotation type name to member names), as the container applies them.
     */
    public record RegisteredQualifiers(Set<DotName> types, Map<String, Set<String>> nonbindingMembers) {
        /** No qualifier registered, no member made non-binding. */
        public static final RegisteredQualifiers NONE = new RegisteredQualifiers(Set.of(), Map.of());

        public RegisteredQualifiers {
            types = Set.copyOf(types);
            nonbindingMembers = Map.copyOf(nonbindingMembers);
        }
    }

    // Application of @Enhancement modifications — delegated to EnhancementApplier.

    public static List<InterceptorDescriptor> applyInterceptorEnhancements(
            List<InterceptorDescriptor> interceptors,
            Map<DotName, List<VaubanClassConfig>> modifications) {
        return EnhancementApplier.applyInterceptorEnhancements(interceptors, modifications);
    }

    /** The beans with the class-level interceptor bindings the extensions added, the frozen ones included. */
    public static List<BeanDescriptor> withClassBindings(List<BeanDescriptor> descriptors,
            Map<DotName, List<VaubanClassConfig>> modifications,
            Map<DotName, List<io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo>> patch, VaubanIndex index) {
        return EnhancementApplier.withClassBindings(descriptors, modifications, patch, index);
    }

    public static List<BeanDescriptor> applyEnhancements(
            List<BeanDescriptor> descriptors,
            Map<DotName, List<VaubanClassConfig>> modifications) {
        return EnhancementApplier.applyEnhancements(descriptors, modifications);
    }

    public static List<ObserverDescriptor> applyObserverEnhancements(
            List<ObserverDescriptor> observers,
            Map<DotName, List<VaubanClassConfig>> modifications) {
        return EnhancementApplier.applyObserverEnhancements(observers, modifications);
    }

    /** Synthesis builder -> descriptor conversion — delegated to {@link SyntheticBeanConverter}. */
    public static BeanDescriptor toBeanDescriptor(VaubanSyntheticBeanBuilder<?> synBean, int slot) {
        return SyntheticBeanConverter.toBeanDescriptor(synBean, slot);
    }
}
